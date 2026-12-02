#!/usr/bin/env python3
"""订单工程 AI 编码评测套件自测（零外部网络、零外部依赖）。"""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

EVAL_DIR = Path(__file__).resolve().parent
REPO_ROOT = EVAL_DIR.parent.parent
sys.path.insert(0, str(EVAL_DIR))

import seed_orders_data  # noqa: E402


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


if __name__ == "__main__":
    unittest.main()
