# Agent 笔记：编码模型由中控按项目代理

状态：已实现

## 先说结论

编码节点以前从本机文件读取长期模型密钥，并直连策略里的上游地址。现在项目可以在中控配置网关：密钥以项目维度密文保存，任务获得只能用于该任务的短时租约，模型调用经 `POST /api/model-gateway/v1/chat/completions` 代理。租约到期、取消或预算用尽后下一次请求会被拒绝；请求不能改写冻结的模型，运行时不能扩大冻结的源码白名单。未配置网关的项目仍走节点本地凭据。实际用量记在任务账本里，供以后核对，本包不算费用。企业真实端点尚未复验。

## 问题

长期密钥放在节点上，会使同一把钥匙被多个任务、甚至误配的项目复用，也无法在中控按任务过期、撤权或限制预算。若让运行时自己改模型地址或把额外文件送进上下文，项目策略就失去约束。A5 签收目前只能申报模型与费用，缺少中控记录的实际 token。把编码出口和运维问答的全局 `cloide.ai.*` 混用，会把管理员个人配置误套到工程任务上。

## 决策

项目负责人或平台管理员通过 `PUT /api/projects/{projectId}/model-gateway` 写入策略，`requestId` 幂等，`expectedVersion` 乐观锁。API Key 使用 `CredentialCipher.encryptForProject`，AAD 为 `cloide:project:{id}:credential:model_api_key`，与用户、服务器、初始化令牌隔离；接口只回掩码。出站 HTTPS 走 `AiEgressPolicy`；`allowInsecureHttp` 只允许回环 HTTP，供模拟端点使用。

编码任务在 `poll` 的 `start` / `continue` / `decision` 中，若项目已启用网关，则附带 `modelProxyUrl`、冻结的 `model` 与 `files`，并在首次签发或轮换时给出 `modelToken`。令牌只存 SHA-256。轮换时旧令牌保留 30 秒宽限。任务取消、终态、发起人失去节点运行权或租约到期后，代理拒绝后续请求。请求体若携带不同 `model` 返回 40304；输入、输出或轮次用尽返回 42908，且在出站前拒绝。

代理是 OpenAI Chat Completions 兼容面，支持流式，不走用户 JWT 或 `ApiResponse` 信封。用量账本只记模型、是否流式、token、状态与时间，不落库提示词或输出。成员可读 `GET .../coding-tasks/{taskId}/model-usage`。编码运行时若收到网关令牌，则改走中控地址，并把本地文件清单与冻结白名单取交集；未配置时行为不变。

Flyway 从 **V61** 起新增三张表。V59、V60 已由合入 preview 的 A5（PR #23，2026-12-03）提供。本分支同步 preview 后，迁移为 V1–V61 连续。

### 正确做法

- 先为项目写入网关策略，再派发编码任务；节点使用 poll 返回的 `modelToken` 访问 `/api/model-gateway/v1`。
- 用模拟端点验证预算、轮换、取消和断线后仍能读取用量。
- 核对费用时读取任务用量 API 中的实际 token，而不是口头申报值。

### 不要这样做

- 不要把项目上游密钥写入节点文件，或在日志、用量 API、poll 以外的响应中打印 `modelToken` 或 API Key。
- 不要让运行时改写租约中的模型，或把白名单以外的文件交给模型。
- 不要把运维诊断/问答的管理员个人 Provider 当作编码出口。
- 不要修改已占用的 V59/V60 脚本；本包只追加 V61。

## 考虑过的备选方案

### 备选方案一：中控只签发短时上游密钥，节点仍直连企业模型

这样实现更短，也减少中控带宽。但它无法在出站前执行预算与模型冻结，用量只能依赖节点回传，撤权后已发出的密钥在过期前仍能直达上游。因此选择中控代理。

### 备选方案二：复用 `cloide.ai.*` 全局或管理员个人配置

运维问答已经有密钥、预算和出口策略，复用能少一张表。但那是管理员个人维度，且系统提示与工具白名单与编码任务不同。编码出口必须按项目隔离，所以独立建网关模块。

## 后果

- 收益：任务级过期与预算、项目级密钥隔离、实际用量可查，为后续费用核对打底；未配置项目保持兼容。
- 代价：模型流量经过中控；流式上游若不返回 usage，本轮 token 可能记为 0（会强制请求 `stream_options.include_usage`）。
- 需要重新评估的触发条件：企业端点复验后若要记金额，再引入单价；把网关实际用量核对进 A5 签收账本的申报值。

## 验证

- `cd server && sh ./mvnw -B -ntp -Dtest=ModelGatewayTests,CredentialCipherTests test`
- 隔离 MySQL：`Acceptance` 之外的 `ModelGatewayMySqlValidationIT`（`RUN_MYSQL_VALIDATION_TESTS=true`）
- 编码运行时：`cd worker && npm test`
- `node scripts/check-openapi.mjs`
- [开发计划](../../../../docs/plans/20261201-B1编码模型统一出口.md)、[开发日志](../../../../docs/logs/20261201-B1编码模型统一出口.md)

## 适用范围

- `server/src/main/java/cloide/server/module/gateway/`
- `server/src/main/resources/db/migration/V61__project_model_gateway.sql`
- `server/src/main/java/cloide/server/security/CredentialCipher.java`
- `server/src/main/java/cloide/server/module/coding/CodingService.java`
- `worker/src/node.mjs`、`worker/src/task.mjs`
- `docs/openapi/openapi-gateway.json`、`docs/openapi/openapi-coding.json`
