#!/usr/bin/env python3
"""
订单工程评测合成数据生成器（零外部语料、固定种子可重放）。

生成与 examples/orders 表结构一致的合成订单与事件测试夹具，
用于保证 AI 编码评测任务集在任意环境下输入完全一致且无第三方数据授权风险。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import random
import uuid
from typing import Any

ITEM_CATALOG = [
    "云原生实践手册",
    "机械键盘-标准版",
    "工业传感器套件",
    "便携显示器-15寸",
    "嵌入式开发板",
    "企业网关许可证",
    "高速固态硬盘-1TB",
    "双端口千兆网卡",
]

STATUS_WEIGHTS = ["pending", "pending", "shipped", "cancelled"]


def generate_dataset(seed: int = 20261202, count: int = 24) -> dict[str, Any]:
    if count <= 0 or count > 500:
        raise ValueError("count must be in 1..500")
    rng = random.Random(seed)
    orders: list[dict[str, Any]] = []
    outbox_events: list[dict[str, Any]] = []

    for idx in range(count):
        order_id = str(uuid.UUID(int=rng.getrandbits(128), version=4))
        item = f"{rng.choice(ITEM_CATALOG)}-{idx + 1:03d}"
        final_status = STATUS_WEIGHTS[idx % len(STATUS_WEIGHTS)]
        version = 1 if final_status == "pending" else 2
        orders.append(
            {
                "id": order_id,
                "item": item,
                "status": final_status,
                "version": version,
            }
        )
        # 所有订单先有 pending(v1) 事件；已流转订单追加 v2 事件
        create_event_id = str(uuid.UUID(int=rng.getrandbits(128), version=4))
        outbox_events.append(
            {
                "eventId": create_event_id,
                "orderId": order_id,
                "orderVersion": 1,
                "status": "pending",
                "sent": True,
            }
        )
        if version == 2:
            transition_event_id = str(uuid.UUID(int=rng.getrandbits(128), version=4))
            outbox_events.append(
                {
                    "eventId": transition_event_id,
                    "orderId": order_id,
                    "orderVersion": 2,
                    "status": final_status,
                    "sent": idx % 3 != 0,
                }
            )

    canonical_bytes = json.dumps({"orders": orders, "outboxEvents": outbox_events}, sort_keys=True, ensure_ascii=False).encode("utf-8")
    digest = hashlib.sha256(canonical_bytes).hexdigest()
    return {
        "schemaVersion": "orders-synthetic-v1",
        "license": "MIT (100% synthetic, generated locally without external corpus)",
        "seed": seed,
        "orderCount": len(orders),
        "eventCount": len(outbox_events),
        "datasetSha256": digest,
        "orders": orders,
        "outboxEvents": outbox_events,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="生成固定种子的订单工程合成评测数据集")
    parser.add_argument("--seed", type=int, default=20261202)
    parser.add_argument("--count", type=int, default=24)
    parser.add_argument("--output", default="", help="可选输出 JSON 文件路径，留空输出到 stdout")
    args = parser.parse_args()

    dataset = generate_dataset(seed=args.seed, count=args.count)
    text = json.dumps(dataset, ensure_ascii=False, indent=2)
    if args.output:
        with open(args.output, "w", encoding="utf-8", newline="\n") as fh:
            fh.write(text + "\n")
    else:
        print(text)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
