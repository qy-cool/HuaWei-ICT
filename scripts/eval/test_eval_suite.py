#!/usr/bin/env python3
"""订单工程 AI 编码评测套件自测（零外部网络、零外部依赖，含 OpenAPI 回环契约测试）。"""

from __future__ import annotations

import http.server
import importlib.util
import json
import subprocess
import sys
import tempfile
import threading
import unittest
import uuid
from pathlib import Path
from typing import Any

EVAL_DIR = Path(__file__).resolve().parent
REPO_ROOT = EVAL_DIR.parent.parent
sys.path.insert(0, str(EVAL_DIR))

import seed_orders_data  # noqa: E402

_runner_spec = importlib.util.spec_from_file_location("run_ai_coding_eval", EVAL_DIR / "run-ai-coding-eval.py")
assert _runner_spec and _runner_spec.loader
eval_runner = importlib.util.module_from_spec(_runner_spec)
_runner_spec.loader.exec_module(eval_runner)


class OrdersEvalSuiteTests(unittest.TestCase):
    def test_task_manifest_covers_t1_to_t4_and_references_real_files(self) -> None:
        manifest = json.loads((EVAL_DIR / "orders-tasks.json").read_text(encoding="utf-8"))
        tasks = manifest["tasks"]
        self.assertEqual(len(tasks), 8)

        ids = [t["id"] for t in tasks]
        self.assertEqual(len(ids), len(set(ids)), "task IDs must be unique")

        categories = {t["category"] for t in tasks}
        self.assertEqual(categories, {"T1", "T2", "T3", "T4"})

        orders_root = REPO_ROOT / manifest["targetProject"]
        self.assertTrue(orders_root.is_dir(), f"target project missing: {orders_root}")
        for task in tasks:
            self.assertIn(task["mode"], {"build", "guarded", "yolo"})
            self.assertTrue(task["allowedFiles"], f"{task['id']} must specify allowedFiles")
            for rel_path in task["allowedFiles"]:
                full = orders_root / rel_path
                self.assertTrue(full.is_file(), f"{task['id']} references missing file: {full}")

    def test_synthetic_dataset_generator_is_deterministic(self) -> None:
        first = seed_orders_data.generate_dataset(seed=20261202, count=16)
        second = seed_orders_data.generate_dataset(seed=20261202, count=16)
        different = seed_orders_data.generate_dataset(seed=20261203, count=16)
        self.assertEqual(first["datasetSha256"], second["datasetSha256"])
        self.assertNotEqual(first["datasetSha256"], different["datasetSha256"])
        self.assertEqual(first["orderCount"], 16)
        self.assertGreaterEqual(first["eventCount"], 16)

    def test_dry_run_runner_produces_complete_report_with_loopback_notice(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_json = Path(tmp) / "summary.json"
            out_md = Path(tmp) / "report.md"
            proc = subprocess.run(
                [
                    sys.executable,
                    str(EVAL_DIR / "run-ai-coding-eval.py"),
                    "--mode",
                    "dry-run",
                    "--output-json",
                    str(out_json),
                    "--output-md",
                    str(out_md),
                ],
                capture_output=True,
                text=True,
                check=True,
                timeout=30,
            )
            stdout_data = json.loads(proc.stdout)
            self.assertTrue(stdout_data["ok"])
            self.assertEqual(stdout_data["summary"]["totalTasks"], 8)

            summary_payload = json.loads(out_json.read_text(encoding="utf-8"))
            self.assertEqual(len(summary_payload["records"]), 8)

            md = out_md.read_text(encoding="utf-8")
            for required_section in [
                "## 1. 版本与端点",
                "## 2. 任务集与合成数据",
                "## 3. 每任务记录",
                "## 4. 汇总（五项指标）",
                "## 5. 清理",
                "不得作为真实 AI 模型效果结论引用",
            ]:
                self.assertIn(required_section, md)

    def test_live_runner_matches_openapi_coding_and_gateway_contracts(self) -> None:
        task_id = str(uuid.uuid4())
        approval_id = str(uuid.uuid4())
        state: dict[str, Any] = {"decided": False, "createdBody": None, "decisionBody": None}

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, format: str, *args: Any) -> None:  # noqa: A002
                return

            def _send(self, code: int, data: Any) -> None:
                raw = json.dumps({"code": 0, "message": "success", "data": data}).encode("utf-8")
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

            def do_POST(self) -> None:  # noqa: N802
                length = int(self.headers.get("Content-Length", "0"))
                body = json.loads(self.rfile.read(length).decode("utf-8"))
                if self.path == "/api/projects/1/coding-tasks":
                    state["createdBody"] = body
                    self._send(
                        200,
                        {
                            "taskId": task_id,
                            "projectId": 1,
                            "serverId": body["serverId"],
                            "repository": body.get("repository", "orders"),
                            "baseSha": body.get("baseSha", "a" * 40),
                            "status": "awaiting_approval",
                            "approvalId": approval_id,
                        },
                    )
                    return
                if self.path == f"/api/projects/1/coding-tasks/{task_id}/decision":
                    state["decisionBody"] = body
                    state["decided"] = True
                    self._send(200, {"taskId": task_id, "status": "ready_for_review", "decision": True})
                    return
                self.send_response(404)
                self.end_headers()

            def do_GET(self) -> None:  # noqa: N802
                if self.path == f"/api/projects/1/coding-tasks/{task_id}":
                    self._send(
                        200,
                        {
                            "taskId": task_id,
                            "baseSha": "a" * 40,
                            "status": "ready_for_review" if state["decided"] else "awaiting_approval",
                            "approvalId": approval_id,
                        },
                    )
                    return
                if self.path.startswith(f"/api/projects/1/coding-tasks/{task_id}/events"):
                    events = [
                        {"seq": 1, "event": {"type": "approval", "approvalId": approval_id, "path": "OrdersApi.java"}},
                        {"seq": 2, "event": {"type": "change", "path": "OrdersApi.java"}},
                    ]
                    self._send(200, events)
                    return
                if self.path == f"/api/projects/1/coding-tasks/{task_id}/model-usage":
                    self._send(
                        200,
                        {
                            "taskId": task_id,
                            "model": "DeepSeek-V3",
                            "leaseStatus": "completed",
                            "budget": {
                                "maxInputTokens": 10000,
                                "maxOutputTokens": 4000,
                                "maxRounds": 12,
                                "usedInputTokens": 420,
                                "usedOutputTokens": 180,
                                "usedRounds": 2,
                            },
                            "calls": [],
                        },
                    )
                    return
                self.send_response(404)
                self.end_headers()

        srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        port = srv.server_address[1]
        thread = threading.Thread(target=srv.serve_forever, daemon=True)
        thread.start()
        try:
            manifest = json.loads((EVAL_DIR / "orders-tasks.json").read_text(encoding="utf-8"))
            rec = eval_runner.run_live_task(
                base_url=f"http://127.0.0.1:{port}",
                token="test-jwt",
                project_id=1,
                server_id=11,
                repository="orders",
                base_sha="a" * 40,
                snapshot_id="",
                task=manifest["tasks"][0],
                poll_interval=0.01,
                task_timeout=10,
                auto_approve=True,
            )
            # 断言严格遵守 openapi-coding.json Create & Decision 契约
            self.assertIn("requestId", state["createdBody"])
            self.assertEqual(state["createdBody"]["serverId"], 11)
            self.assertNotIn("allowedFiles", state["createdBody"])
            self.assertEqual(state["decisionBody"], {"approvalId": approval_id, "allow": True})
            self.assertEqual(rec["status"], "ready_for_review")
            self.assertEqual(rec["approvals"], 1)
            self.assertEqual(rec["promptTokens"], 420)
            self.assertEqual(rec["completionTokens"], 180)
            self.assertEqual(rec["totalTokens"], 600)
            self.assertFalse(rec["testPassed"])
        finally:
            srv.shutdown()
            srv.server_close()


if __name__ == "__main__":
    unittest.main()
