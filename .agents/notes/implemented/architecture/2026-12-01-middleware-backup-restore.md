# Agent 笔记：把节点中间件备份恢复接到中控

状态：已实现

## 先说结论

节点上已有 PostgreSQL、Redis、RabbitMQ 的备份与恢复工具，但以前只能在机器上手工执行。现在项目成员通过中控 API 登记实例并发起作业，成功后分别读到「备份已生成」和「已恢复并核验」。作业走独立于 `job.execute` v1 的 `middleware.*` 协议；同一作业的丢失回执只对账，不再第二次调用工具。本轮没有对真实中间件实例做演练，不能把单元测试当成真实验收。

## 问题

备份工具如果只在节点本地使用，中控无法对账、也无法在项目授权下阻止越权操作。把备份塞进仓库测试作业会扩大 `job.execute` 信封，并让旧 Agent 在清单里遇到未知字段而无法启动。恢复若覆盖源实例，一次失败会同时毁掉原始数据。宣布“已核验”却不检查证据形状，会把“脚本退出码为 0”误当成业务数据已按恢复点边界回来。

## 决策

中控只登记实例引用和可对账作业，真正执行仍调用 `deploy/middleware/instance.py` 与 `postgres_pitr.py`。恢复目标必须是新的空目录。节点先发送 `middleware.ready`，并在能力中声明 `middleware.ops.v1`，中控才派发。未声明该能力时返回 `MIDDLEWARE_CAPABILITY_MISSING`（40914），给未合并的快照基线预留 40910–40913。清单新增可选 `middleware` 字段，必须先升级能识别该字段的 Agent 再改清单。

成功备份的证据至少包含 `sha256` 与 `bytes`。成功恢复时，PostgreSQL 要能说明源库订单、目标订单以及源库仍可写入；PITR 还要包含恢复点名称、实际重放位置，以及点后被排除的订单。Redis 持久型核对键和剩余 TTL，缓存型只记录空缓存并以应用为准。RabbitMQ 分开给出拓扑核对和业务消息 ID。证据不合格时中控拒绝写入成功终态。

### 正确做法

- 调用 `/api/projects/{projectId}/middleware/operations` 发起备份或恢复，用同一 `requestId` 重放以取得原作业。
- 在作业清单中登记允许操作的实例路径，由节点执行器拒绝未登记路径。

### 不要这样做

- 不要把中间件路径或工具参数放进 `job.execute`。
- 不要对源实例做原地恢复，也不要在没有真实实例时把夹具结果写成演练通过。

## 考虑过的备选方案

### 复用 job.execute

可以少一条协议，但会修改已冻结的作业信封，并迫使所有节点同时升级。因此单独增加 `middleware.*`。

### 一开始继续用 V54，合并前再改号

preview 当时止于 V53，本分支最初从 V54 追加。随后为与未合并的 A3（V54–V56）并行合入，用新提交把尚未执行的脚本调整为 V57，而不是改写历史或修改已执行脚本。

## 后果

- 项目成员可以在授权范围内对账备份和恢复，丢回执不会重复执行。
- 节点必须先升级再写入 `middleware` 配置；未升级节点不会被派发。
- 真实 Docker 中间件演练（`pitr_smoke.py` / `smoke.py`）仍是待验证项。
- 迁移现为 V57，可与未合并 A3 的 V54–V56 并行合入 preview；A4 若再追加迁移从 V58 起。

## 验证

- 中控：`sh ./mvnw -Dtest=MiddlewarePostgresTests,MiddlewareRedisRabbitTests test`
- 节点：`go test ./internal/middleware ./internal/jobs ./cmd/cloide-agent`
- 契约与文档：`node scripts/check-openapi.mjs`、`node .agents/skills/hwict-docs/scripts/check-docs-links.mjs`、`node .agents/skills/hwict-notes/scripts/verify-agent-notes.mjs`
- 计划与协议：[B2 计划](../../../../docs/plans/20261201-B2中间件备份恢复接入中控.md)、[middleware-ops-v1](../../../../docs/protocol/middleware-ops-v1.md)
- 恢复证据原则仍见[有状态服务的恢复证据](2026-11-12-stateful-recovery-evidence.md)

## 适用范围

- `server/src/main/java/cloide/server/module/middleware/`
- `server/src/main/resources/db/migration/V57__middleware_operations.sql`
- `agent/internal/middleware/`
- `docs/openapi/openapi-middleware.json`
- `docs/protocol/middleware-ops-v1.md`
