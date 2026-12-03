# 订单工程 AI 编码评测套件（`scripts/eval/`）

本目录将[数据集与评测设计](../../docs/competition/数据集与评测设计.md)（提案稿）落地为可执行的合成任务集与评测脚本，供队长定稿与接入真实模型端点（如华为云 MaaS）后采集可复现指标。

## 文件说明

| 文件 | 作用 |
|---|---|
| `orders-tasks.json` | 基于 `examples/orders` 编写的 8 条**提案样例任务**（覆盖 T1 业务功能、T2 边界与并发、T3 缓存一致性、T4 消息幂等；不预设正式任务规模，最终增删与定稿待队长确认），全部引用仓库真实存在的文件路径 |
| `seed_orders_data.py` | 固定种子（默认 `20261202`）合成订单与事件夹具生成器；100% 本地合成，无外部语料授权问题 |
| `run-ai-coding-eval.py` | 评测执行器：支持 `dry-run` 回环演练（仅验证脚本与报告链路，不产出真实 AI 结论）与 `live` 真实中控端点采集，按[可量化效果](../../docs/competition/可量化效果.md)第 3 节模板生成 Markdown 报告 |
| `test_eval_suite.py` | 零外网 Python `unittest` 校验：核验所有任务目标文件存在、合成数据确定性、回环运行与报告生成 |

## 快速运行

```bash
# 1. 运行套件自测
python3 -m unittest scripts/eval/test_eval_suite.py -v

# 2. 生成固定种子合成测试数据
python3 scripts/eval/seed_orders_data.py --seed 20261202 --count 24

# 3. 演练评测报告生成（回环模式，不作为 AI 效果结论）
python3 scripts/eval/run-ai-coding-eval.py --mode dry-run

# 4. 接入真实模型端点后采集可复现评测日志（凭据走环境变量，不入库）
CLOIDE_TOKEN=<JWT> python3 scripts/eval/run-ai-coding-eval.py \
  --mode live \
  --base-url https://SERVER_IP_OR_DOMAIN/cloide \
  --project-id 1 \
  --server-id 11 \
  --repository orders \
  --base-sha <40位提交SHA> \
  --model-label "Huawei-MaaS/<model>" \
  --auto-approve \
  --output-md docs/logs/YYYYMMDD-AI编码评测.md
```
