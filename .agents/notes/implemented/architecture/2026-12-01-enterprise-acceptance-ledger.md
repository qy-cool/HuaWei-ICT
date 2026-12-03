# Agent 笔记：需求级企业签收账本与两种入口来源

状态：已实现

## 先说结论

A5 要求“从模板新建”和“导入已有工程”各完成一次订单需求并由企业签收。中控现在给每个仓库绑定代次记下入口来源（V59），并新增签收账本（V60）：开发者以一次 A4 合并运行为锚点登记需求，中控自己从库里汇总 PR、编码任务与人工审批、合并 SHA、测试作业、制品和各环境发布，列出缺口；项目负责人或平台管理员（不能是登记人本人）签收或驳回，签收时证据冻结并记下 SHA-256。模型、令牌用量和费用目前只能由登记人申报，响应中单独放在 `declared`，中控不核实。真实 GitHub、模型计费与双机发布仍要在企业试点中产生，本包不替代它们。

## 问题

验收设计要求每类入口独立记录原需求、操作人、snapshotId、实际 mergeSha、jobId、退出码、制品摘要、节点回执、模型标识、用量、计费依据和人工介入点。这些事实分散在 A1–A4 的多张表里：入口来源根本没有落库（模板新建和导入走同一张绑定表），发布溯源也不回填需求（`taskId` 恒为空）。如果让试点人员手工抄这些字段，数字容易抄错，事后也无法证明签收时看到的是哪一版证据。

## 决策

**入口来源记在绑定代次上。** `RepositoryService.connect` 只在新建代次时写 `entry_mode`：带 `requestId` 的模板新建写 `template`、模板全名与 `creation_request_id`；`/import` 写 `import`。已有绑定的重放和改名同步不改写。解绑后再导入同一仓库是新代次，按本次方式记录。V59 前的代次保持空值，证据里显示 `unknown`，不推测。

**签收记录以合并运行为锚点。** `POST /api/projects/{projectId}/acceptance-records` 要求同项目的 `mergeRunId`，一条合并运行至多一条记录。登记人需是项目开发者及以上。`requestId` 按 `(项目, 登记人, requestId)` 幂等，参数摘要不同就返回 409（费用按数值比较，标题去首尾空白）。

**证据由中控汇总，不收客户端提交。** 链路是：合并运行 → 绑定代次（入口来源）→ `project_github_pulls`（PR 与编码任务）→ `project_coding_decisions`（每次人工审批）→ `project_runs`（状态、退出码、检出提交）→ 该作业的 `project_artifacts` → 这些制品的 `project_releases`。任一环节缺失只写进 `gaps`，不抛错，签收人能看到完整现状。缺口码中 `merge_sha_unconfirmed`、`job_missing`、`job_not_succeeded`、`artifact_missing`、`artifact_commit_mismatch` 阻塞签为 `accepted`（返回 40915）；审批、测试/生产发布和申报字段缺失只列出，由签收人判断。

**签收时冻结。** `POST .../{recordId}/sign-off` 需要项目负责人或平台管理员，且不能是登记人（40303）。服务在同一事务里 `SELECT ... FOR UPDATE` 锁住记录，重算证据，把 JSON 原文写入 `evidence_json` 并记录其 SHA-256，之后读取一律返回冻结版本，上游数据被回滚或改写也不影响。已签收的记录不能改；同一签收人以相同结论重放返回原结果，其他情况 409。

**发布溯源补上需求。** `ReleaseProvenanceService` 在找到合并运行后，用 PR 号反查 `project_github_pulls.task_id` 填出 `taskId`；PR 不是平台任务发起的就保持空。

### 正确做法

- 新增证据环节时，在 `AcceptanceService.collect` 里按项目归属查询，缺失时加缺口码并同步 OpenAPI 枚举。
- 需要“申报值”的字段放进 `declared`，并在契约里写明中控未核实。
- 跨项目访问一律走 `ProjectAccess`，让其他项目用户与不存在的项目得到同样的 404。

### 不要这样做

- 不要让客户端提交 mergeSha、jobId、制品摘要等证据字段；它们必须由中控从账本读出。
- 不要在签收后重新计算证据或允许改结论，也不要允许登记人自己签收。
- 不要为 V59 之前的绑定代次回填入口来源，或把申报的模型、费用当成已核实事实展示。

## 考虑过的备选方案

### 把入口来源放在 `project_github_repositories` 活动行

改动最小，旧的列表接口也能直接带出。但活动行在解绑时会被删除，重绑后无法区分两个代次各自是怎样接入的；签收证据需要的是“那次合并发生时的代次”，所以放在不可变的绑定历史上。

### 签收时直接引用 A4 的发布溯源接口

溯源接口以“一次发布”为单位，A5 签收以“一次需求/合并”为单位，后者要同时看测试和生产两次发布、编码任务的人工审批与失败作业。复用溯源会漏掉没有发布的失败场景，因此单独汇总。

### 证据只存摘要、读时重算

存储更省，但上游行被回滚或清理后就无法复现签收时看到的内容。冻结完整 JSON（MEDIUMTEXT）加 SHA-256 更符合审计要求，代价是每条签收多存几 KB。

### 由中控读取模型网关的真实用量

更可信，但 B1 统一模型出口尚未实现，节点各自持有模型凭据。现阶段只能申报，并在响应中明确区分。

## 后果

- 收益：两种入口的每次需求都有同一口径的可审计记录；签收不再依赖人工抄写，A5-01 权限矩阵可在 CI 中复跑。
- 代价：签收证据只到中控已知的事实为止。节点侧真实执行、模型计费和企业网络都要等试点补证；冻结 JSON 会随签收数量增长。
- 重新评估的触发条件：B1 统一模型出口落地（改为读取真实用量）；需要多级会签或企业外部审批系统时。

## 验证

从仓库根加载 JDK 21 环境，在 `server/` 运行 `sh ./mvnw -B -ntp test`，并运行 `node scripts/check-openapi.mjs`。聚焦用例：`AcceptanceServiceTests`（完整链路、冻结、幂等、自签拒绝、阻塞缺口、驳回、历史代次 unknown）、`ProjectPermissionMatrixTests`（A5-01 矩阵）、`GitHubIntegrationTests.bindingGenerationsRecordTemplateOrImportEntry`、`ReleaseProvenanceTests`。隔离 MySQL 用 `AcceptanceMySqlValidationIT`。实测命令、数字与时间见[开发日志](../../../../docs/logs/20261201-A5两种入口与企业签收.md)。

## 适用范围

- `server/src/main/resources/db/migration/V59__repository_entry_origin.sql`
- `server/src/main/resources/db/migration/V60__project_acceptance_records.sql`
- `server/src/main/java/cloide/server/module/acceptance/AcceptanceController.java`
- `server/src/main/java/cloide/server/module/acceptance/AcceptanceService.java`
- `server/src/main/java/cloide/server/module/repository/RepositoryService.java`
- `server/src/main/java/cloide/server/module/release/ReleaseProvenanceService.java`
- `server/src/test/java/cloide/server/module/acceptance/AcceptanceServiceTests.java`
- `server/src/test/java/cloide/server/module/acceptance/ProjectPermissionMatrixTests.java`
- `server/src/test/java/cloide/server/module/acceptance/AcceptanceMySqlValidationIT.java`
- `docs/openapi/openapi-acceptance.json`
- `docs/plans/20261201-A5两种入口与企业签收.md`
- `docs/logs/20261201-A5两种入口与企业签收.md`
