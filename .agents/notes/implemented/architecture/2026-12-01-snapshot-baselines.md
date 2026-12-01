# Agent 笔记：作业、编码任务与工作区共用快照基线

状态：已实现

## 先说结论

项目里的测试作业、编码任务和工作区可以引用同一份已经钉住的提交快照。调用方既可以只交快照编号，也可以继续只交节点本地仓库名和提交 SHA。中控在写成功记录之前先确认仓库绑定仍有效、目标节点已经同步好这份快照；对不上或还跑不起来时返回带现场信息的冲突，而不是先创建一条事后无法执行的记录。工作区改基线必须走单独接口，并检查运行代次与工作树是否干净。派发给节点的测试作业仍是原来的 `job.execute` v1 信封。

## 问题

A1 已经能钉住提交，A2 已经能把对应包同步到指定节点。但作业、编码任务和工作区创建时仍各自接收仓库名和 SHA，调用方可能指向尚未同步的提交，或与快照、已撤销的绑定不一致。工作区若在有未提交改动时被静默换成另一基线，会丢掉本地修改或让节点检出失败。

## 决策

三条创建路径共用 `SourceBaselineService.resolve`。只给快照时，中控读取快照的提交、绑定代次和 `repo_name`，并把作业/编码任务的 `repository` 填成该登记名。只给旧字段时行为与现网一致，不要求存在 A2 同步记录。新旧字段同时出现时，SHA 必须等于快照提交，仓库名必须等于 `repo_name` 或 `remote_id` 的十进制写法，否则返回 `SOURCE_BASELINE_CONFLICT`（40910）。携带快照时还要检查活动绑定和目标节点上状态为 `ready` 的同步记录，否则分别返回 `SOURCE_BINDING_INACTIVE`（40912）和 `SOURCE_SYNC_NOT_READY`（40911），`data` 里带快照、节点、同步状态等信息，并且不插入成功行。

工作区新建受管实例时可绑定快照，只用于填充空卷。已有工作区改基线走 `POST /api/projects/{projectId}/workspaces/{id}/baseline`。调用方须为工作区所有者或项目管理员，`expectedGeneration` 必须等于当前运行代次。已经绑定过基线或实际运行过的工作区，必须先通过 `POST /api/workspace-agent/{id}/working-tree` 上报当前代次且干净（无未提交修改、无未跟踪文件）的工作树；否则返回 `WORKSPACE_BASELINE_BLOCKED`（40913）。成功后写入新快照并递增运行代次；同一 `requestId` 在参数一致且结果仍有效时幂等返回，已被后续换基线取代则冲突。

迁移按表拆成 V54（作业）、V55（编码任务）、V56（工作区及换基线账本），均为可空列，不为历史行回填虚构快照。作业和编码任务派发载荷仍只含解析后的仓库名与提交，不含 `snapshot_id`。

## 考虑过的备选方案

给 `job.execute` 增加带 `snapshot_id` 的新版本，能让节点自己再解析快照，但会迫使节点升级，也把“能否执行”的判断推迟到接单之后。扩展既有 `observations` 上报工作树，会改变旧 Agent 的契约。把同步检查也加到旧的仓库名加 SHA 路径，会破坏节点上已预登记仓库、尚无 A2 同步记录的现网用法。

## 后果

调用方可以用一份快照在三种资源上对齐同一提交，失败时能根据错误 `data` 判断是来源冲突、绑定撤销还是同步未完成。代价是创建路径多了一次快照与同步查询；工作区改基线需要节点先上报工作树，旧 Agent 在升级前不能给已运行工作区换基线。旧的仓库名加 SHA 路径仍然不检查同步记录，误指向节点上不存在的提交时，仍会在执行阶段失败。

## 验证

从仓库根加载 JDK 21 环境后，在 `server/` 运行 `sh ./mvnw -B -ntp test`，并运行 `node scripts/check-openapi.mjs`。聚焦用例包括 `SourceBaselineServiceTests`、`ProjectRunBaselineTests`、`WorkspaceBaselineTests`、`CodingBaselineTests` 和 `SourceBaselineGateTests`。2026-12-01 在本机得到 970 项测试全部通过，OpenAPI 17 份契约通过。计划与过程见[开发计划](../../../../docs/plans/20261201-A3统一快照基线.md)和[开发日志](../../../../docs/logs/20261201-A3统一快照基线.md)。本轮未跑真实 MySQL 迁移 IT。

## 适用范围

- `server/src/main/java/cloide/server/module/repository/SourceBaselineService.java`
- `server/src/main/java/cloide/server/module/job/`
- `server/src/main/java/cloide/server/module/coding/`
- `server/src/main/java/cloide/server/module/workspace/`
- `server/src/main/resources/db/migration/V54__snapshot_baselines.sql`
- `server/src/main/resources/db/migration/V55__coding_snapshot_baselines.sql`
- `server/src/main/resources/db/migration/V56__workspace_snapshot_baselines.sql`
- `docs/openapi/openapi-job.json`
- `docs/openapi/openapi-coding.json`
- `docs/openapi/openapi-workspace.json`
- `docs/protocol/node-jobs-v1.md`
