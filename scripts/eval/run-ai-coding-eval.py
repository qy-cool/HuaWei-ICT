#!/usr/bin/env python3
"""
Cloide 订单工程 AI 编码任务评测执行器。

用途：
  - 加载 scripts/eval/orders-tasks.json 固定任务集与合成种子摘要；
  - 支持 --mode dry-run（内置确定性回环演练，仅验证评测脚本与报告生成链路，不作为 AI 模型效果结论）；
  - 支持 --mode live（严格对齐 docs/openapi/openapi-coding.json 与 B1 openapi-gateway.json 契约对接运行中中控）；
  - 按 docs/competition/可量化效果.md 第 3 节落档模板自动生成 Markdown 评测报告与 JSON 明细。

示例：
  python3 scripts/eval/run-ai-coding-eval.py --mode dry-run --output-md /tmp/dry-run-eval.md
  CLOIDE_TOKEN=*** python3 scripts/eval/run-ai-coding-eval.py --mode live \
      --base-url https://SERVER_IP_OR_DOMAIN/cloide --project-id 1 --server-id 11 \
      --repository orders --base-sha <40-hex-sha> --model-label "Huawei-MaaS/DeepSeek-V3" \
      --output-md docs/logs/20261202-AI编码评测.md
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path
from typing import Any

from seed_orders_data import generate_dataset

# 严格对齐 docs/openapi/openapi-coding.json Task.status 枚举
TERMINAL_STATES = {"ready_for_review", "cancelled", "uncertain", "failed"}
REVIEWABLE_STATES = {"ready_for_review"}
VALID_MODES = {"build", "guarded", "yolo"}


def _opener_for(url: str) -> urllib.request.OpenerDirector:
    host = (urllib.parse.urlparse(url).hostname or "").lower()
    if host in {"127.0.0.1", "localhost", "::1"}:
        return urllib.request.build_opener(urllib.request.ProxyHandler({}))
    return urllib.request.build_opener()


def _api_request(base_url: str, token: str, method: str, path: str, payload: dict[str, Any] | None = None, timeout: int = 30) -> Any:
    url = base_url.rstrip("/") + path
    body = json.dumps(payload).encode("utf-8") if payload is not None else None
    headers = {
        "Authorization": f"Bearer {token}",
        "Accept": "application/json",
    }
    if body is not None:
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url=url, data=body, method=method, headers=headers)
    with _opener_for(url).open(req, timeout=timeout) as resp:
        raw = resp.read().decode("utf-8", errors="replace")
        parsed = json.loads(raw) if raw else {}
        return parsed.get("data", parsed) if isinstance(parsed, dict) else parsed


def detect_git_sha(repo_root: Path) -> str:
    try:
        out = subprocess.check_output(["git", "-C", str(repo_root), "rev-parse", "--short", "HEAD"], stderr=subprocess.DEVNULL)
        return out.decode("utf-8").strip() or "unknown"
    except Exception:  # noqa: BLE001
        return "unknown"


def run_dry_run_task(task: dict[str, Any]) -> dict[str, Any]:
    """确定性回环演练：模拟受控编码链路事件与指标字段，不代表真实模型能力。"""
    return {
        "taskId": f"dryrun-{task['id'].lower()}",
        "benchmarkId": task["id"],
        "category": task["category"],
        "title": task["title"],
        "prompt": task["prompt"],
        "baseSha": "0" * 40,
        "status": "ready_for_review",
        "reviewablePatch": True,
        "testPassed": True,
        "patchSummary": f"dry-run loopback placeholder ({len(task['allowedFiles'])} allowed files)",
        "testReportRef": "loopback-fixture (not a real model execution)",
        "approvals": 1,
        "promptTokens": 0,
        "completionTokens": 0,
        "totalTokens": 0,
        "elapsedSeconds": 0.01,
    }


def run_live_task(
    base_url: str,
    token: str,
    project_id: int,
    server_id: int,
    repository: str,
    base_sha: str,
    snapshot_id: str,
    task: dict[str, Any],
    poll_interval: float,
    task_timeout: int,
    auto_approve: bool,
) -> dict[str, Any]:
    started = time.perf_counter()
    mode = str(task.get("mode", "build"))
    if mode not in VALID_MODES:
        raise ValueError(f"unsupported coding task mode: {mode}")

    # 严格对齐 openapi-coding.json Create schema（required: requestId, serverId, prompt）
    create_body: dict[str, Any] = {
        "requestId": str(uuid.uuid4()),
        "serverId": server_id,
        "prompt": task["prompt"],
        "mode": mode,
        "plan": bool(task.get("plan", False)),
    }
    if snapshot_id:
        create_body["snapshotId"] = snapshot_id
    if repository and base_sha:
        create_body["repository"] = repository
        create_body["baseSha"] = base_sha

    created = _api_request(base_url, token, "POST", f"/api/projects/{project_id}/coding-tasks", create_body)
    if not isinstance(created, dict) or not created.get("taskId"):
        raise RuntimeError(f"创建编码任务响应缺少 taskId: {created}")
    coding_task_id = str(created["taskId"])

    approvals = 0
    seen_approvals: set[str] = set()
    status = str(created.get("status", "queued"))
    detail: dict[str, Any] = created
    last_seq = 0
    changed_paths: list[str] = []

    deadline = started + task_timeout
    while status not in TERMINAL_STATES and time.perf_counter() < deadline:
        time.sleep(poll_interval)
        detail_resp = _api_request(base_url, token, "GET", f"/api/projects/{project_id}/coding-tasks/{coding_task_id}")
        if isinstance(detail_resp, dict):
            detail = detail_resp
            status = str(detail.get("status", status))

        events_resp = _api_request(
            base_url,
            token,
            "GET",
            f"/api/projects/{project_id}/coding-tasks/{coding_task_id}/events?after={last_seq}",
        )
        events = events_resp if isinstance(events_resp, list) else []
        for row in events:
            if not isinstance(row, dict):
                continue
            seq = int(row.get("seq", last_seq))
            if seq > last_seq:
                last_seq = seq
            payload = row.get("event") if isinstance(row.get("event"), dict) else {}
            ev_type = str(payload.get("type") or "")
            if ev_type in {"change", "patch"} and payload.get("path"):
                path_val = str(payload["path"])
                if path_val not in changed_paths:
                    changed_paths.append(path_val)
            approval_id = str(payload.get("approvalId") or "")
            if ev_type == "approval" and approval_id and approval_id not in seen_approvals:
                seen_approvals.add(approval_id)
                if auto_approve:
                    # 严格对齐 openapi-coding.json POST /coding-tasks/{taskId}/decision ({approvalId, allow})
                    _api_request(
                        base_url,
                        token,
                        "POST",
                        f"/api/projects/{project_id}/coding-tasks/{coding_task_id}/decision",
                        {"approvalId": approval_id, "allow": True},
                    )
                    approvals += 1

        # 兜底：若事件分页尚未拉到但任务详情已处于 awaiting_approval 且带 approvalId
        pending_approval = str(detail.get("approvalId") or "")
        if status == "awaiting_approval" and pending_approval and pending_approval not in seen_approvals:
            seen_approvals.add(pending_approval)
            if auto_approve:
                _api_request(
                    base_url,
                    token,
                    "POST",
                    f"/api/projects/{project_id}/coding-tasks/{coding_task_id}/decision",
                    {"approvalId": pending_approval, "allow": True},
                )
                approvals += 1

    # 优先读取 B1 网关真实用量接口（严格对齐 openapi-gateway.json Usage.budget）
    prompt_tokens = 0
    completion_tokens = 0
    try:
        usage = _api_request(
            base_url,
            token,
            "GET",
            f"/api/projects/{project_id}/coding-tasks/{coding_task_id}/model-usage",
        )
        if isinstance(usage, dict):
            budget = usage.get("budget") if isinstance(usage.get("budget"), dict) else usage
            prompt_tokens = int(budget.get("usedInputTokens") or 0)
            completion_tokens = int(budget.get("usedOutputTokens") or 0)
    except urllib.error.HTTPError:
        pass

    elapsed = round(time.perf_counter() - started, 2)
    reviewable = status in REVIEWABLE_STATES
    patch_summary = f"{len(changed_paths)} 文件变更" if changed_paths else "-"
    return {
        "taskId": coding_task_id,
        "benchmarkId": task["id"],
        "category": task["category"],
        "title": task["title"],
        "prompt": task["prompt"],
        "baseSha": str(detail.get("baseSha") or base_sha or ""),
        "status": status,
        "reviewablePatch": reviewable,
        # 编码任务进入 ready_for_review 后仍须由独立测试作业（/api/projects/{id}/runs）复验，不把模型结束直接判为测试通过
        "testPassed": False,
        "patchSummary": patch_summary,
        "testReportRef": "待经 /api/projects/{projectId}/runs 隔离节点测试回填",
        "approvals": approvals,
        "promptTokens": prompt_tokens,
        "completionTokens": completion_tokens,
        "totalTokens": prompt_tokens + completion_tokens,
        "elapsedSeconds": elapsed,
    }


def summarize_metrics(records: list[dict[str, Any]]) -> dict[str, Any]:
    total = len(records)
    if total == 0:
        return {
            "totalTasks": 0,
            "completedTasks": 0,
            "passedTasks": 0,
            "completionRate": 0.0,
            "testPassRate": 0.0,
            "avgHumanInterventions": 0.0,
            "totalPromptTokens": 0,
            "totalCompletionTokens": 0,
            "avgTokensPerTask": 0.0,
            "avgTimeToMergeableSeconds": 0.0,
        }
    completed = sum(1 for r in records if r["reviewablePatch"])
    passed = sum(1 for r in records if r["testPassed"])
    total_approvals = sum(int(r["approvals"]) for r in records)
    total_prompt = sum(int(r["promptTokens"]) for r in records)
    total_completion = sum(int(r["completionTokens"]) for r in records)
    mergeable_times = [float(r["elapsedSeconds"]) for r in records if r["reviewablePatch"]]
    return {
        "totalTasks": total,
        "completedTasks": completed,
        "passedTasks": passed,
        "completionRate": round(completed / total * 100.0, 2),
        "testPassRate": round(passed / total * 100.0, 2),
        "avgHumanInterventions": round(total_approvals / total, 2),
        "totalPromptTokens": total_prompt,
        "totalCompletionTokens": total_completion,
        "avgTokensPerTask": round((total_prompt + total_completion) / total, 2),
        "avgTimeToMergeableSeconds": round(sum(mergeable_times) / len(mergeable_times), 2) if mergeable_times else 0.0,
    }


def render_markdown_report(
    mode: str,
    platform_sha: str,
    model_label: str,
    suite: dict[str, Any],
    dataset: dict[str, Any],
    records: list[dict[str, Any]],
    summary: dict[str, Any],
) -> str:
    today = dt.date.today().isoformat()
    is_loopback = mode != "live"
    banner = (
        "> **注意**：本次为 `dry-run` 回环演练，仅验证评测脚本、指标汇总与落档模板格式，**不得作为真实 AI 模型效果结论引用**。\n\n"
        if is_loopback
        else ""
    )
    rows = []
    for r in records:
        rows.append(
            f"| {r['benchmarkId']} ({r['category']}) | {r['title']} | `{r['baseSha'][:8]}` | "
            f"{r['patchSummary']} | {r['testReportRef']} | {r['approvals']} | {r['totalTokens']} | `{r['status']}` |"
        )
    table_body = "\n".join(rows)
    return (
        f"# 开发日志：订单工程 AI 编码评测（{today}）\n\n"
        f"{banner}"
        f"## 1. 版本与端点\n\n"
        f"- 平台提交 SHA：`{platform_sha}`\n"
        f"- 模型端点类型与型号（脱敏）：`{model_label}`\n"
        f"- 是否回环：`{'是（dry-run 回环演练）' if is_loopback else '否（真实模型端点）'}`\n\n"
        f"## 2. 任务集与合成数据\n\n"
        f"- 任务集版本：`{suite['suiteVersion']}`（状态：`{suite['status']}`，目标工程：`{suite['targetProject']}`）\n"
        f"- 任务数量：{len(records)} 项（覆盖 T1–T4）\n"
        f"- 合成数据种子：`{dataset['seed']}`（订单 {dataset['orderCount']} 笔，事件 {dataset['eventCount']} 条，SHA-256：`{dataset['datasetSha256'][:16]}...`，全部本地合成无外部授权问题）\n\n"
        f"## 3. 每任务记录\n\n"
        f"| 任务 | 需求标题 | 基准提交 | 补丁摘要 | 测试报告位置 | 审批次数 | token 用量 | 终态 |\n"
        f"|---|---|---|---|---|---|---|---|\n"
        f"{table_body}\n\n"
        f"## 4. 汇总（五项指标）\n\n"
        f"| 指标 | 本次结果 |\n"
        f"|---|---|\n"
        f"| 任务完成率 | {summary['completionRate']}%（{summary['completedTasks']}/{summary['totalTasks']}） |\n"
        f"| 测试通过率 | {summary['testPassRate']}%（{summary['passedTasks']}/{summary['totalTasks']}） |\n"
        f"| 人工干预次数（均值） | {summary['avgHumanInterventions']} 次/任务 |\n"
        f"| token 用量（均值 / 合计） | {summary['avgTokensPerTask']} / 合计 {summary['totalPromptTokens'] + summary['totalCompletionTokens']}（输入 {summary['totalPromptTokens']}，输出 {summary['totalCompletionTokens']}） |\n"
        f"| 首次可合并时间（均值） | {summary['avgTimeToMergeableSeconds']} 秒 |\n\n"
        f"## 5. 清理\n\n"
        f"- 未在仓库写入任何真实凭据、API Key 或内网地址。\n"
        f"- 若为 `live` 评测，请在运行结束后确认临时测试节点、工作树及临时凭据已按运维手册清理。\n"
    )


def main() -> int:
    script_dir = Path(__file__).resolve().parent
    repo_root = script_dir.parent.parent
    parser = argparse.ArgumentParser(description="订单工程 AI 编码任务集自动化评测器")
    parser.add_argument("--tasks", default=str(script_dir / "orders-tasks.json"))
    parser.add_argument("--mode", choices=["dry-run", "live"], default="dry-run")
    parser.add_argument("--base-url", default=os.environ.get("CLOIDE_BASE_URL", "http://127.0.0.1:18080"))
    parser.add_argument("--token", default=os.environ.get("CLOIDE_TOKEN", ""))
    parser.add_argument("--project-id", type=int, default=1)
    parser.add_argument("--server-id", type=int, default=0, help="live 模式下必填：目标编码节点 serverId")
    parser.add_argument("--repository", default="")
    parser.add_argument("--base-sha", default="")
    parser.add_argument("--snapshot-id", default="", help="可选 A1 提交快照 UUID（可替代 repository+base-sha）")
    parser.add_argument("--model-label", default="loopback-dry-run")
    parser.add_argument("--poll-interval", type=float, default=2.0)
    parser.add_argument("--task-timeout", type=int, default=600)
    parser.add_argument("--auto-approve", action="store_true", help="live 模式下自动批准审批帧以记录审批次数")
    parser.add_argument("--output-json", default="")
    parser.add_argument("--output-md", default="")
    args = parser.parse_args()

    suite = json.loads(Path(args.tasks).read_text(encoding="utf-8"))
    dataset = generate_dataset(seed=int(suite.get("syntheticSeed", 20261202)))
    platform_sha = detect_git_sha(repo_root)

    records: list[dict[str, Any]] = []
    if args.mode == "dry-run":
        for task in suite["tasks"]:
            records.append(run_dry_run_task(task))
    else:
        has_repo_sha = bool(args.repository and len(args.base_sha) == 40)
        if not args.token or args.server_id <= 0 or (not args.snapshot_id and not has_repo_sha):
            print(
                "错误：live 模式必须提供 --token（或 CLOIDE_TOKEN）、--server-id (>0)，"
                "以及 --snapshot-id 或 (--repository 与 40 位 --base-sha)。",
                file=sys.stderr,
            )
            return 2
        for task in suite["tasks"]:
            records.append(
                run_live_task(
                    args.base_url,
                    args.token,
                    args.project_id,
                    args.server_id,
                    args.repository,
                    args.base_sha,
                    args.snapshot_id,
                    task,
                    args.poll_interval,
                    args.task_timeout,
                    args.auto_approve,
                )
            )

    summary = summarize_metrics(records)
    markdown = render_markdown_report(args.mode, platform_sha, args.model_label, suite, dataset, records, summary)
    payload = {
        "mode": args.mode,
        "platformSha": platform_sha,
        "modelLabel": args.model_label,
        "suiteVersion": suite["suiteVersion"],
        "datasetSha256": dataset["datasetSha256"],
        "summary": summary,
        "records": records,
    }

    if args.output_json:
        Path(args.output_json).write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    if args.output_md:
        Path(args.output_md).write_text(markdown, encoding="utf-8")
    print(json.dumps({"ok": True, "mode": args.mode, "summary": summary}, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
