#!/usr/bin/env python3
"""
S3 / 华为云 OBS 兼容制品存储连通与完整性自检脚本（AWS Signature V4）。

用途：
  1. 在不把 AK/SK 写入仓库的前提下，从环境变量读取 CLOIDE_ARTIFACTS_S3_* 配置；
  2. 执行 PUT -> HEAD -> GET -> SHA-256 校验 -> DELETE 清理完整闭环；
  3. 内置 --self-test 模式，起本机回环模拟 S3 服务完成零外网脚本自验。

示例：
  CLOIDE_ARTIFACTS_S3_ENDPOINT=https://obs.cn-north-4.myhuaweicloud.com \
  CLOIDE_ARTIFACTS_S3_REGION=cn-north-4 CLOIDE_ARTIFACTS_S3_BUCKET=my-bucket \
  CLOIDE_ARTIFACTS_S3_ACCESS_KEY=*** CLOIDE_ARTIFACTS_S3_SECRET_KEY=*** \
      python3 scripts/api-test/verify-obs-artifacts.py
  python3 scripts/api-test/verify-obs-artifacts.py --self-test
"""

from __future__ import annotations

import argparse
import datetime as dt
import hashlib
import hmac
import http.server
import json
import os
import sys
import threading
import urllib.error
import urllib.parse
import urllib.request
import uuid
from typing import Any

EMPTY_SHA256 = hashlib.sha256(b"").hexdigest()


def _hmac(key: bytes, msg: str) -> bytes:
    return hmac.new(key, msg.encode("utf-8"), hashlib.sha256).digest()


def _encode_path(key: str) -> str:
    return "/".join(urllib.parse.quote(seg, safe="-_.~") for seg in key.split("/"))


def build_object_url(endpoint: str, bucket: str, key: str, path_style: bool, allow_insecure_http: bool) -> str:
    parsed = urllib.parse.urlparse(endpoint.strip().rstrip("/"))
    scheme = (parsed.scheme or "").lower()
    if scheme != "https" and not (scheme == "http" and allow_insecure_http):
        raise ValueError("endpoint 必须使用 https（仅回环测试可加 --allow-insecure-http）")
    if not parsed.hostname:
        raise ValueError("endpoint 缺少主机名")
    encoded_key = _encode_path(key.strip("/"))
    port = f":{parsed.port}" if parsed.port else ""
    base_path = parsed.path.rstrip("/")
    if path_style:
        return f"{scheme}://{parsed.hostname}{port}{base_path}/{urllib.parse.quote(bucket, safe='-_.~')}/{encoded_key}"
    return f"{scheme}://{bucket}.{parsed.hostname}{port}{base_path}/{encoded_key}"


def sigv4_headers(
    method: str,
    url: str,
    region: str,
    access_key: str,
    secret_key: str,
    payload_sha256: str,
    content_type: str | None = None,
) -> dict[str, str]:
    now = dt.datetime.now(dt.timezone.utc)
    amz_date = now.strftime("%Y%m%dT%H%M%SZ")
    date_stamp = now.strftime("%Y%m%d")
    parsed = urllib.parse.urlparse(url)
    host = parsed.hostname.lower() if parsed.hostname else ""
    if parsed.port and not ((parsed.scheme == "https" and parsed.port == 443) or (parsed.scheme == "http" and parsed.port == 80)):
        host = f"{host}:{parsed.port}"

    headers: dict[str, str] = {
        "host": host,
        "x-amz-content-sha256": payload_sha256,
        "x-amz-date": amz_date,
    }
    if content_type:
        headers["content-type"] = content_type

    sorted_keys = sorted(headers.keys())
    canonical_headers = "".join(f"{k}:{headers[k]}\n" for k in sorted_keys)
    signed_headers = ";".join(sorted_keys)
    canonical_request = "\n".join(
        [method, parsed.path or "/", "", canonical_headers, signed_headers, payload_sha256]
    )
    scope = f"{date_stamp}/{region}/s3/aws4_request"
    string_to_sign = "\n".join(
        [
            "AWS4-HMAC-SHA256",
            amz_date,
            scope,
            hashlib.sha256(canonical_request.encode("utf-8")).hexdigest(),
        ]
    )
    k_date = _hmac(("AWS4" + secret_key).encode("utf-8"), date_stamp)
    k_region = _hmac(k_date, region)
    k_service = _hmac(k_region, "s3")
    k_signing = _hmac(k_service, "aws4_request")
    signature = hmac.new(k_signing, string_to_sign.encode("utf-8"), hashlib.sha256).hexdigest()

    out = {
        "x-amz-date": amz_date,
        "x-amz-content-sha256": payload_sha256,
        "Authorization": f"AWS4-HMAC-SHA256 Credential={access_key}/{scope}, SignedHeaders={signed_headers}, Signature={signature}",
    }
    if content_type:
        out["Content-Type"] = content_type
    return out


def _opener_for(url: str) -> urllib.request.OpenerDirector:
    host = (urllib.parse.urlparse(url).hostname or "").lower()
    if host in {"127.0.0.1", "localhost", "::1"}:
        return urllib.request.build_opener(urllib.request.ProxyHandler({}))
    return urllib.request.build_opener()


def send_s3(method: str, url: str, headers: dict[str, str], body: bytes | None = None, timeout: int = 30) -> tuple[int, bytes]:
    req = urllib.request.Request(url=url, data=body, method=method, headers=headers)
    opener = _opener_for(url)
    try:
        with opener.open(req, timeout=timeout) as resp:
            return resp.status, resp.read()
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read() if exc.fp else b""


def run_probe(
    endpoint: str,
    region: str,
    bucket: str,
    prefix: str,
    access_key: str,
    secret_key: str,
    path_style: bool,
    allow_insecure_http: bool,
    timeout: int,
) -> dict[str, Any]:
    payload = f"cloide-obs-probe-{uuid.uuid4()}".encode("utf-8")
    digest = hashlib.sha256(payload).hexdigest()
    clean_prefix = prefix.strip("/")
    rel_key = f"{digest[:2]}/{digest}/probe-blob"
    key = f"{clean_prefix}/{rel_key}" if clean_prefix else rel_key
    url = build_object_url(endpoint, bucket, key, path_style, allow_insecure_http)

    put_status, _ = send_s3(
        "PUT",
        url,
        sigv4_headers("PUT", url, region, access_key, secret_key, digest, "application/octet-stream"),
        payload,
        timeout,
    )
    if not (200 <= put_status < 300):
        raise RuntimeError(f"PUT 失败 HTTP {put_status}")

    head_status, _ = send_s3(
        "HEAD",
        url,
        sigv4_headers("HEAD", url, region, access_key, secret_key, EMPTY_SHA256),
        None,
        timeout,
    )
    if not (200 <= head_status < 300):
        raise RuntimeError(f"HEAD 失败 HTTP {head_status}")

    get_status, fetched = send_s3(
        "GET",
        url,
        sigv4_headers("GET", url, region, access_key, secret_key, EMPTY_SHA256),
        None,
        timeout,
    )
    if not (200 <= get_status < 300):
        raise RuntimeError(f"GET 失败 HTTP {get_status}")
    fetched_sha = hashlib.sha256(fetched).hexdigest()
    if fetched_sha != digest:
        raise RuntimeError(f"SHA-256 校验失败: expected={digest}, actual={fetched_sha}")

    del_status, _ = send_s3(
        "DELETE",
        url,
        sigv4_headers("DELETE", url, region, access_key, secret_key, EMPTY_SHA256),
        None,
        timeout,
    )

    return {
        "endpoint": urllib.parse.urlparse(endpoint).netloc,
        "region": region,
        "bucket": bucket,
        "path_style": path_style,
        "object_key": key,
        "sha256": digest,
        "bytes": len(payload),
        "put_status": put_status,
        "head_status": head_status,
        "get_status": get_status,
        "delete_status": del_status,
        "cleanup_ok": 200 <= del_status < 300,
    }


def run_self_test() -> int:
    store: dict[str, bytes] = {}

    class Handler(http.server.BaseHTTPRequestHandler):
        def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
            return

        def do_PUT(self) -> None:  # noqa: N802
            assert (self.headers.get("Authorization") or "").startswith("AWS4-HMAC-SHA256 Credential=SELF-AK/")
            length = int(self.headers.get("Content-Length", "0"))
            store[self.path] = self.rfile.read(length)
            self.send_response(200)
            self.end_headers()

        def do_HEAD(self) -> None:  # noqa: N802
            self.send_response(200 if self.path in store else 404)
            self.end_headers()

        def do_GET(self) -> None:  # noqa: N802
            data = store.get(self.path)
            if data is None:
                self.send_response(404)
                self.end_headers()
                return
            self.send_response(200)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_DELETE(self) -> None:  # noqa: N802
            store.pop(self.path, None)
            self.send_response(204)
            self.end_headers()

    srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    port = srv.server_address[1]
    thread = threading.Thread(target=srv.serve_forever, daemon=True)
    thread.start()
    try:
        res = run_probe(
            endpoint=f"http://127.0.0.1:{port}",
            region="cn-north-4",
            bucket="cloide-selftest",
            prefix="artifacts",
            access_key="SELF-AK",
            secret_key="SELF-SK",
            path_style=True,
            allow_insecure_http=True,
            timeout=10,
        )
        assert res["cleanup_ok"] is True
        assert len(store) == 0
        print(json.dumps({"mode": "self-test", "ok": True, "result": res}, ensure_ascii=False, indent=2))
        return 0
    finally:
        srv.shutdown()
        srv.server_close()


def main() -> int:
    parser = argparse.ArgumentParser(description="S3 / 华为云 OBS 兼容对象存储连通性自检")
    parser.add_argument("--endpoint", default=os.environ.get("CLOIDE_ARTIFACTS_S3_ENDPOINT", ""))
    parser.add_argument("--region", default=os.environ.get("CLOIDE_ARTIFACTS_S3_REGION", "cn-north-4"))
    parser.add_argument("--bucket", default=os.environ.get("CLOIDE_ARTIFACTS_S3_BUCKET", ""))
    parser.add_argument("--prefix", default=os.environ.get("CLOIDE_ARTIFACTS_S3_PREFIX", "artifacts"))
    parser.add_argument("--access-key", default=os.environ.get("CLOIDE_ARTIFACTS_S3_ACCESS_KEY", ""))
    parser.add_argument("--secret-key", default=os.environ.get("CLOIDE_ARTIFACTS_S3_SECRET_KEY", ""))
    parser.add_argument(
        "--path-style",
        action="store_true",
        default=os.environ.get("CLOIDE_ARTIFACTS_S3_PATH_STYLE", "false").lower() == "true",
    )
    parser.add_argument(
        "--allow-insecure-http",
        action="store_true",
        default=os.environ.get("CLOIDE_ARTIFACTS_S3_ALLOW_INSECURE_HTTP", "false").lower() == "true",
    )
    parser.add_argument("--timeout", type=int, default=30)
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()

    if args.self_test:
        return run_self_test()

    if not all([args.endpoint, args.region, args.bucket, args.access_key, args.secret_key]):
        print("错误：必须通过参数或 CLOIDE_ARTIFACTS_S3_* 环境变量提供完整连接信息（或使用 --self-test）。", file=sys.stderr)
        return 2

    try:
        res = run_probe(
            args.endpoint,
            args.region,
            args.bucket,
            args.prefix,
            args.access_key,
            args.secret_key,
            args.path_style,
            args.allow_insecure_http,
            args.timeout,
        )
    except Exception as exc:  # noqa: BLE001
        print(json.dumps({"ok": False, "error": str(exc)}, ensure_ascii=False, indent=2), file=sys.stderr)
        return 1

    print(json.dumps({"mode": "live", "ok": True, "result": res}, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
