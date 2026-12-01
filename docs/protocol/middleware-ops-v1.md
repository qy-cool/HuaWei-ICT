# 节点中间件备份与恢复 v1

在已认证的 `/ws/agent` 上使用独立于 [仓库测试作业](node-jobs-v1.md) 的帧族。节点必须先发送 `middleware.ready`，并在作业能力的 `actions` 中声明 `middleware.ops.v1`，中控才会派发。旧 Agent 不会收到这些帧。`job.execute` v1 信封不变。

节点执行仍调用本仓库已有工具：[独立中间件实例](../../deploy/middleware/README.md) 中的 `instance.py` 与 PostgreSQL 的 `postgres_pitr.py`。恢复目标必须是新的空目录，不得覆盖源实例。

| 帧 | 发送方 | payload / 行为 |
|---|---|---|
| `middleware.ready` | Agent | `protocol_version: 1`。连接后协商，并可触发中控重发当前作业。 |
| `middleware.execute` | 中控 | `operation_id` 为小写 UUID，`project_id` 为正整数，`action` 为 `backup` 或 `restore`，`kind` 为 `postgres`、`redis-persistent`、`redis-cache` 或 `rabbitmq`，`mode` 为 `logical` 或 `pitr`，`instance_path`、`archive_path` 为节点绝对路径，恢复时另有 `target_path`，PITR 可带 `point_label`、`base_id`、`point_name`，`deadline` 为 UTC RFC3339。重发保持原请求。 |
| `middleware.accepted` | Agent | `operation_id`。已写入节点账本。 |
| `middleware.result` | Agent | `operation_id, status, evidence, output`。状态为 `succeeded`、`failed`、`cancelled` 或 `uncertain`。成功备份的 evidence 含摘要与字节数；成功恢复的 evidence 含该类型的核验字段。`output` 为有界说明。 |
| `middleware.result.ack` | 中控 | `operation_id`。中控须先保存终态再确认。Agent 停止主动重发，保留记录供重复派发对账。同一终态再次到达只对账，不第二次调用工具。 |

## 节点配置

在作业清单中增加可选的 `middleware` 数组（绝对目录、类型，可选 PITR 归档目录）。**必须先升级能识别该字段的 Agent，再改清单**；旧版解析对未知字段严格失败。工具脚本路径由节点管理员保证 `PATH` 或清单中的 `middleware_tools` 可找到 `instance.py` 与 `postgres_pitr.py`。省略 `middleware` 时节点不上报 `middleware.ops.v1`。

## 核验证据

- PostgreSQL 逻辑恢复：源实例订单、恢复实例订单、源库在恢复后仍可写入。
- PostgreSQL PITR：另含恢复点名称与实际重放 LSN；恢复点前订单保留，点后订单列入 `excludedOrders` 且不得出现在目标，源库保持点后数据并可继续写入。
- Redis 持久型：键名与剩余 TTL（秒）。缓存型按现有工具记录空缓存、以应用为准。
- RabbitMQ：`topologyVerified` 与业务 `messageIds` 分列，不把“导出 definitions 成功”单独当作消息已恢复。

## 账本与故障

节点按中控地址与节点 ID 分开保存中间件作业账本，写盘方式与仓库作业相同：先写临时文件再原子改名。同一 `operation_id` 且参数一致的重发返回原接单或终态；参数变化则拒绝。进程启动时已接单但无终态则回报 `uncertain`。中控在截止时间加约 5 分钟宽限后仍无回执则标记 `uncertain`，节点回归后的真实回执可覆盖核实。中控每次派发前复核发起人对该节点仍有执行权（项目开发者及以上、节点仍在 dev/test）；尚未下发（`queued`）的操作若已失权则直接记为 `cancelled`、`last_error=actor_revoked` 且不发帧，已被节点接收的操作仍按原 ID 重投以便对账。
