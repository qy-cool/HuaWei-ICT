#!/usr/bin/env python3
"""
华为云 MaaS（ModelArts Studio）等 OpenAI 兼容模型端点自检脚本。

用途：
  1. 在不把 API Key 写入仓库的前提下，从环境变量或命令行读取目标端点配置；
  2. 验证非流式 JSON 结构化输出（对齐 Cloide 运维 AI 与编码任务契约）；
  3. 验证流式 SSE 及 stream_options.include_usage 是否返回真实 token 用量（对齐 B1 网关记账）；
  4. 内置 --self-test 模式，起本机回环模拟服务端完成零外网脚本自验。

示例：
  AI_BASE_URL=https://api.modelarts-maas.com/v1 AI_API_KEY=*** AI_MODEL=DeepSeek-V3 \
      python3 scripts/api-test/verify-huawei-maas.py
  python3 scripts/api-test/verify-huawei-maas.py --self-test
"""

from __future__ import annotations

import argparse
import http.server
import json
import os
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Any


def mask_secret(value: str) -> str:
    if len(value) <= 8:
        return "***"
    return f"{value[:4]}...{value[-4:]}"


def build_chat_url(base_url: str, allow_insecure_http: bool) -> str:
    parsed = urllib.parse.urlparse(base_url.strip())
    scheme = (parsed.scheme or "").lower()
    if scheme != "https" and not (scheme == "http" and allow_insecure_http):
        raise ValueError("base_url 必须使用 https（仅回环测试可加 --allow-insecure-http）")
    if not parsed.netloc:
        raise ValueError("base_url 缺少主机名")
    clean = base_url.strip().rstrip("/")
    if clean.endswith("/chat/completions"):
        return clean
    return f"{clean}/chat/completions"


def _opener_for(url: str) -> urllib.request.OpenerDirector:
    host = (urllib.parse.urlparse(url).hostname or "").lower()
    if host in {"127.0.0.1", "localhost", "::1"}:
        return urllib.request.build_opener(urllib.request.ProxyHandler({}))
    return urllib.request.build_opener()


def post_json(url: str, api_key: str, payload: dict[str, Any], timeout: int) -> tuple[int, str, float]:
    data = json.dumps(payload).encode("utf-8")
    req = urllib.request.Request(
        url=url,
        data=data,
        method="POST",
        headers={
            "Authorization": f"Bearer {api_key}",
            "Content-Type": "application/json",
            "Accept": "text/event-stream" if payload.get("stream") else "application/json",
        },
    )
    opener = _opener_for(url)
    start = time.perf_counter()
    try:
        with opener.open(req, timeout=timeout) as resp:
            body = resp.read().decode("utf-8", errors="replace")
            elapsed_ms = (time.perf_counter() - start) * 1000.0
            return resp.status, body, elapsed_ms
    except urllib.error.HTTPError as exc:
        body = exc.read().decode("utf-8", errors="replace") if exc.fp else ""
        elapsed_ms = (time.perf_counter() - start) * 1000.0
        return exc.code, body, elapsed_ms


def parse_sse_response(raw_sse: str) -> tuple[str, dict[str, Any] | None, int]:
    chunks = 0
    content_parts: list[str] = []
    usage: dict[str, Any] | None = None
    for raw_line in raw_sse.splitlines():
        line = raw_line.strip()
        if not line.startswith("data:"):
            continue
        payload = line[5:].strip()
        if not payload or payload == "[DONE]":
            continue
        event = json.loads(payload)
        chunks += 1
        if isinstance(event.get("usage"), dict):
            usage = event["usage"]
        for choice in event.get("choices") or []:
            delta = choice.get("delta") or {}
            if isinstance(delta.get("content"), str):
                content_parts.append(delta["content"])
    return "".join(content_parts), usage, chunks


def run_checks(base_url: str, api_key: str, model: str, timeout: int, allow_insecure_http: bool) -> dict[str, Any]:
    chat_url = build_chat_url(base_url, allow_insecure_http)

    # 1. 非流式结构化 JSON 响应校验（对齐运维诊断与告警解释 JSON 契约）
    non_stream_payload = {
        "model": model,
        "temperature": 0,
        "max_tokens": 128,
        "messages": [
            {
                "role": "system",
                "content": (
                    "Reply with exactly one JSON object and no markdown fences: "
                    '{"status":"ok","service":"cloide-maas-check"}'
                ),
            },
            {"role": "user", "content": "Return the health check JSON object."},
        ],
    }
    status1, body1, latency1 = post_json(chat_url, api_key, non_stream_payload, timeout)
    if status1 != 200:
        raise RuntimeError(f"非流式调用失败 HTTP {status1}: {body1[:300]}")
    parsed1 = json.loads(body1)
    message_text = parsed1["choices"][0]["message"]["content"].strip()
    structured = json.loads(message_text)
    usage1 = parsed1.get("usage") or {}

    # 2. 流式 SSE + stream_options.include_usage 校验（对齐 B1 项目网关流式记账）
    stream_payload = {
        "model": model,
        "temperature": 0,
        "max_tokens": 64,
        "stream": True,
        "stream_options": {"include_usage": True},
        "messages": [{"role": "user", "content": "Reply with one short word: ready"}],
    }
    status2, body2, latency2 = post_json(chat_url, api_key, stream_payload, timeout)
    if status2 != 200:
        raise RuntimeError(f"流式调用失败 HTTP {status2}: {body2[:300]}")
    stream_text, usage2, chunk_count = parse_sse_response(body2)
    if chunk_count == 0 or not stream_text.strip():
        raise RuntimeError("流式响应未解析到有效内容分片")

    return {
        "endpoint": urllib.parse.urlparse(chat_url).netloc,
        "model": model,
        "api_key_masked": mask_secret(api_key),
        "non_stream": {
            "http_status": status1,
            "latency_ms": round(latency1, 2),
            "json_valid": isinstance(structured, dict),
            "usage": {
                "prompt_tokens": usage1.get("prompt_tokens", 0),
                "completion_tokens": usage1.get("completion_tokens", 0),
            },
        },
        "stream": {
            "http_status": status2,
            "latency_ms": round(latency2, 2),
            "chunks": chunk_count,
            "include_usage_supported": bool(
                usage2 and (usage2.get("prompt_tokens", 0) > 0 or usage2.get("completion_tokens", 0) > 0)
            ),
            "usage": {
                "prompt_tokens": (usage2 or {}).get("prompt_tokens", 0),
                "completion_tokens": (usage2 or {}).get("completion_tokens", 0),
            },
        },
    }


class _LoopbackMaasHandler(http.server.BaseHTTPRequestHandler):
    def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
        return

    def do_POST(self) -> None:  # noqa: N802
        if self.path != "/v1/chat/completions":
            self.send_response(404)
            self.end_headers()
            return
        if self.headers.get("Authorization") != "Bearer self-test-secret-key":
            self.send_response(401)
            self.end_headers()
            return
        length = int(self.headers.get("Content-Length", "0"))
        req = json.loads(self.rfile.read(length).decode("utf-8"))
        if req.get("stream"):
            sse = (
                'data: {"choices":[{"delta":{"content":"rea"}}]}\n\n'
                'data: {"choices":[{"delta":{"content":"dy"}}]}\n\n'
                'data: {"choices":[],"usage":{"prompt_tokens":12,"completion_tokens":3}}\n\n'
                "data: [DONE]\n\n"
            ).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Content-Length", str(len(sse)))
            self.end_headers()
            self.wfile.write(sse)
            return
        resp = {
            "id": "chatcmpl-selftest",
            "choices": [
                {
                    "index": 0,
                    "message": {
                        "role": "assistant",
                        "content": '{"status":"ok","service":"cloide-maas-check"}',
                    },
                }
            ],
            "usage": {"prompt_tokens": 24, "completion_tokens": 11},
        }
        raw = json.dumps(resp).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


def run_self_test() -> int:
    srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _LoopbackMaasHandler)
    port = srv.server_address[1]
    thread = threading.Thread(target=srv.serve_forever, daemon=True)
    thread.start()
    try:
        result = run_checks(
            base_url=f"http://127.0.0.1:{port}/v1",
            api_key="self-test-secret-key",
            model="loopback-maas-model",
            timeout=10,
            allow_insecure_http=True,
        )
        assert result["non_stream"]["json_valid"] is True
        assert result["non_stream"]["usage"]["prompt_tokens"] == 24
        assert result["stream"]["include_usage_supported"] is True
        assert result["stream"]["usage"]["completion_tokens"] == 3
        print(json.dumps({"mode": "self-test", "ok": True, "result": result}, ensure_ascii=False, indent=2))
        return 0
    finally:
        srv.shutdown()
        srv.server_close()


def main() -> int:
    parser = argparse.ArgumentParser(description="华为云 MaaS / OpenAI 兼容模型端点自检脚本")
    parser.add_argument("--base-url", default=os.environ.get("AI_BASE_URL", ""))
    parser.add_argument("--api-key", default=os.environ.get("AI_API_KEY", ""))
    parser.add_argument("--model", default=os.environ.get("AI_MODEL", ""))
    parser.add_argument("--timeout", type=int, default=30)
    parser.add_argument("--allow-insecure-http", action="store_true")
    parser.add_argument("--self-test", action="store_true", help="启动本机回环模拟端点验证脚本自身")
    args = parser.parse_args()

    if args.self_test:
        return run_self_test()

    if not args.base_url or not args.api_key or not args.model:
        print("错误：必须通过参数或环境变量提供 AI_BASE_URL、AI_API_KEY、AI_MODEL（或使用 --self-test）。", file=sys.stderr)
        return 2

    try:
        result = run_checks(args.base_url, args.api_key, args.model, args.timeout, args.allow_insecure_http)
    except Exception as exc:  # noqa: BLE001
        print(json.dumps({"ok": False, "error": str(exc)}, ensure_ascii=False, indent=2), file=sys.stderr)
        return 1

    print(json.dumps({"mode": "live", "ok": True, "result": result}, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
