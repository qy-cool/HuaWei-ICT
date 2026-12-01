# Agent 笔记：合并后自动重测与发布溯源

状态：已实现

## 先说结论

平台管理员可以为已绑定的 GitHub 仓库写下 merge-build-policy：指定接受合并的目标分支、dev/test 测试节点、服务名和被授权的执行人。已签名 webhook 在确认「已登记 PR 被合并进该目标分支」后，按 `(remote_id, binding_generation, pull_number, policy_version)` 只登记一次合并运行，并派发一个测试作业。合并 SHA 必须出现在已签名 payload 的 `merge_commit_sha` 中才会派发；缺失则进入 `awaiting_confirmation`，等后续带同一业务键且带合法 SHA 的投递再确认。发布侧新增只读 `GET /api/projects/{projectId}/releases/{releaseId}/provenance`，按已落库证据拼接制品、作业、快照和合并运行；没有合并账本时返回空值和来源说明，不为历史发布回填虚构证明。本包不自动提升生产，也不改 `job.execute` v1。

## 问题

仓库集成已经能接收签名 webhook，并把已登记 PR 的状态推进到 `merged`（后到的 open/closed 不会覆盖）。发布链路也能要求「成功作业 + 同一节点 + 同一提交」才能登记制品。但合并事件不会自动创建可对账的重测运行，发布页也无法从一次发布反查这次合并的 SHA 和 PR。若每次投递都新建作业，乱序或重复 delivery 会把同一次合并测两次；若在 payload 还没有最终 SHA 时就派发，作业可能钉住错误提交。

## 决策

策略由平台管理员通过 `PUT /api/projects/{projectId}/repositories/{repositoryId}/merge-build-policy` 追加版本，`expectedVersion` 必须等于当前版本（无策略时为 0），同一管理员的同一 `requestId` 参数一致则返回原版本，否则返回 `SOURCE_REQUEST_CONFLICT`（40908）。`executorId` 必须对目标项目和节点 `canRun`（仅 dev/test）。项目成员可通过 GET 读取当前版本。

已有 `RepositoryService.webhook` 在 HMAC 校验和 delivery 去重之后，若 PR 状态被解析为 `merged`，则调用 `MergeBuildService.onMergedPull`。只处理：本项目已在 `project_github_pulls` 登记的 PR、当前活动绑定、已启用且 `targetRef` 与 PR 目标分支一致（GitHub 的 `base.ref` 会规范成 `refs/heads/...`）的策略。合并 SHA 只从已签名 payload 读取，单元测试和本包实现都不向 GitHub 发网络请求。

合并运行的唯一键是 `(remote_id, binding_generation, pull_number, policy_version)`，而不是把 `merge_sha` 放进唯一索引：这样「先到、尚无 SHA」和「后到、带 SHA」仍是同一行；若同一键下出现两个不同的已确认 SHA，则把该行暂停为 `paused` / `ambiguous_merge_sha`，不派第二份作业。执行人当时不能跑目标节点时，登记为 `paused` / `executor_cannot_run`，以便对账而不是静默丢弃。

派发走 `ProjectRunService.createForExecutor`：不依赖 webhook 线程上的登录会话，调用前再次检查 `canRun`，并直接使用已解析的仓库登记名与合并 SHA。若目标节点对该提交已有 `ready` 的 A2 同步，则带上对应 `snapshotId`；否则走旧的仓库名加 SHA 路径。作业幂等键由合并运行 ID 派生，重复确认不会再插入第二份作业。节点领取并 `finish` 后，合并运行同步为 `succeeded` 或 `failed`；失败输出留在 `project_runs`，现有 `ArtifactService` 仍拒绝非成功作业，本包不另开口子。作业派发信封仍是 `job.execute` v1，不含 `snapshot_id`。

溯源接口不在 `/environments/{environment}/releases` 之下，避免和环境列表或发布动作混淆。`source` 为 `merge_build`、`node_build_without_merge_run` 或 `manual_upload_missing_node_origin`。`taskId` 由合并运行登记的 PR 在 `project_github_pulls` 中反查平台编码任务（A5 起，2026-12-01）；PR 不是平台任务发起或没有合并运行时保持 null，不为了「看起来完整」去猜测。

Flyway 使用 **V58**。A3 使用 V54–V56，B2 使用 V57（二者均已于 2026-12-01 合入 preview），本包不修改这些已有脚本。

### 正确做法

- 只在已签名、已去重、且 PR 已登记为合并时写入合并运行。
- 用后续带 `merge_commit_sha` 的签名投递确认 `awaiting_confirmation`，不要在单测里访问 GitHub。
- 溯源只读已落库行；没有合并运行就返回空字段和 `source` 说明。

### 不要这样做

- 不要把 A4 的迁移写成 V54–V57，或改已执行/已占用的脚本。
- 不要在 webhook 里用当前 HTTP 登录身份创建作业，或在没有 SecurityContext 时调用需要 principal 的 `SourceBaselineService.resolve`。
- 不要为失败测试开放制品上传，也不要由合并运行自动发起生产发布。
- 不要为历史手工上传回填虚构的 PR 或 merge SHA。

## 考虑过的备选方案

### 在唯一键中包含 mergeSha

这与「一次合并一个运行」的字面业务键一致，但 H2/MySQL 中 NULL SHA 的唯一性不利于 `awaiting_confirmation`。先按 PR 与策略版本占一行，再用 SHA 冲突暂停，能覆盖乱序确认。

### 由中控在 webhook 内向 GitHub 再查一次 merge commit

能处理 payload 暂时没有 SHA 的情况，但会让现有 `GitHubIntegrationTests` 和离线单元测试产生出站依赖。本包用可对账的 `awaiting_confirmation` 和后续签名投递代替，把完整的崩溃重试确认器留到有隔离出口的联调。

### 把 provenance 挂在环境路径下

与既有发布动作 URL 一致，但一次发布的溯源并不需要调用方先选环境，也容易和部署/回滚搞混。因此使用 `/api/projects/{projectId}/releases/{releaseId}/provenance`。

## 后果

- 收益：重复或乱序的合并投递只对应一次重测；发布可以区分「来自合并运行的节点构建」「仅有节点作业、没有合并账本」和「手工上传」。
- 代价：确认 SHA 依赖后续签名 payload；中控若在 `awaiting_confirmation` 期间崩溃且 GitHub 不再重放带 SHA 的事件，该行会一直等待，直到将来补上确认器。
- 需要重新评估的触发条件：要对接企业 Git 出口、崩溃后主动向 GitHub 确认，或要在没有 ready 快照时自动发起 A2 同步。

## 验证

从仓库根加载 JDK 21 环境后，在 `server/` 运行 `sh ./mvnw -B -ntp test`，并运行 `node scripts/check-openapi.mjs`。聚焦用例为 `MergeBuildTests`（策略幂等、忽略无策略/未登记 PR、一次派发、待确认后补 SHA、冲突 SHA 暂停、ready 快照关联）和 `ReleaseProvenanceTests`（手工上传不虚构合并证明、作业可反查合并运行）。既有 `GitHubIntegrationTests` 在未挂策略服务时保持无出站、用例通过。实测命令与时间见[开发日志](../../../../docs/logs/20261201-A4合并后自动重测与发布溯源.md)。2026-12-01 16:11:15（亚洲/上海，UTC+8）全量 `sh ./mvnw -B -ntp test` 为 979 通过、0 失败。本轮未跑真实 GitHub 合并，也未启动隔离 MySQL 做 V58 IT。

## 适用范围

- `server/src/main/resources/db/migration/V58__merge_build_runs.sql`
- `server/src/main/java/cloide/server/module/repository/MergeBuildService.java`
- `server/src/main/java/cloide/server/module/repository/SourceController.java`
- `server/src/main/java/cloide/server/module/repository/RepositoryService.java`
- `server/src/main/java/cloide/server/module/job/ProjectRunService.java`
- `server/src/main/java/cloide/server/module/release/ReleaseProvenanceController.java`
- `server/src/main/java/cloide/server/module/release/ReleaseProvenanceService.java`
- `server/src/test/java/cloide/server/module/job/MergeBuildTests.java`
- `server/src/test/java/cloide/server/module/release/ReleaseProvenanceTests.java`
- `docs/openapi/openapi-repository.json`
- `docs/openapi/openapi-release.json`
- `docs/plans/20261201-A4合并后自动重测与发布溯源.md`
- `docs/logs/20261201-A4合并后自动重测与发布溯源.md`
