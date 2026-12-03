# Cloide 企业自托管软件工程平台架构

截至 2026-12-02（`preview` 分支，Flyway V61），企业可以在一套 Java 中控登记多个项目、环境和 Linux 节点，并按项目维护仓库绑定代次、不可变提交快照、节点源码同步、统一快照基线、合并后自动重测与发布溯源，以及经中控账本派发的中间件备份恢复。本轮以项目 REST API、节点协议和后端测试为交付入口；平台管理台的框架由项目负责人另行选定，早期临时浏览器客户端的实测保留在验收日志中。工作区网关可直接对接 code-server，测试、AI 编码和业务部署在各自授权的节点执行。Android 继续提供监控、告警和终端入口。阶段目标和排期见[总体规划](../plans/20261112-企业自托管AI软件工程平台总体规划.md)与[下一轮开发计划](../plans/20261112-现状盘点与下一轮开发计划.md)。产品目标与云厂商解耦原则见[产品定位](../intro/product-positioning.md)与[部署与基础设施选项](deployment-options.md)。

## 一项任务经过哪些进程

```mermaid
flowchart LR
    Caller["授权 API 调用方"] -->|"HTTPS 项目 REST、日志游标"| Java["Java 中控"]
    User["开发者浏览器"]
    Java --> MySQL["平台 MySQL"]
    Java --> MQ["可选 RabbitMQ / Outbox"]
    Java --> Objects["本地持久制品目录"]
    Java <-->|"GitHub App API / 已验签 webhook"| GitHub["企业 GitHub 仓库"]
    User -->|"独立工作区域名"| Guard["工作区会话代理"]
    Guard -->|"凭据校验"| Java
    Guard -->|"预设私网连接"| IDE["code-server / 人类工作卷"]
    Agent["Go Agent / 隔离测试环境"] -->|"主动 WSS 作业、HTTPS 上传器"| Java
    Pi["Node.js / Pi 编码进程"] -->|"HTTPS 领取任务和回报事件"| Java
    Pi -->|"节点策略指定端点"| Model["企业模型"]
    Target["Linux 发布执行器"] -->|"HTTPS 认领、下载、回执"| Java
    Target --> App["目标服务 / 活动版本"]
    App --> Data["业务 PostgreSQL、Redis、RabbitMQ"]
```

节点角色可以分机，也可以在同一主机用独立身份运行。中控维护项目授权、任务状态和制品索引。业务请求直接在应用和它的中间件之间传递，业务网络、应用账号及其恢复目标由安装方配置。节点能连到中控后，仍须从应用节点验证到每个业务依赖的连通性和读写结果。[工程 API 接入](../ops-manual/工程工作台接入.md) · [订单参考工程](../../examples/orders/README.md)

| 环节 | 数据和状态怎样传递 | 目前的交接点 |
|---|---|---|
| 1. 仓库进入项目与快照同步（A1/A2） | 平台管理员通过 GitHub App 导入组织仓库或从指定模板创建私有仓库。中控维护按 `remote_id` 单调递增的绑定代次、允许来源策略与不可变提交快照（V51）；受管同步进程按快照拉取并打包 Git bundle，节点凭短期授权经 `source.sync.v1` 断点续传、按 `rev-parse` 逐字节核验后原子安装（V53）。 | 协议、回环夹具与隔离 MySQL 8.4.13（V51/V53）均已验证。企业真实 GitHub App 安装、受信 Git 出口与双机源码同步真实验收待完成。[GitHub 接入](../ops/github-app-repositories.md) |
| 2. 人在 IDE 开发（A3） | 浏览器从中控取得一次性工作区票据，工作区域名兑换自己的会话。会话代理验证身份，再将 HTTP 和 WebSocket 转到该实例。工作区已支持绑定 A1 快照基线与独立换基线接口（V56），要求目标节点具备 `ready` 同步并检查工作树状态。 | 管理员预设所有者、节点、域名、证书、私网映射、工作树和持久卷。中控侧快照基线与换基线已在 H2 回归通过；真实节点工作树上报与双机换基线联调待完成。[工作区部署](../../deploy/workspace/README.md) |
| 3. AI 改动与审查（A3） | 中控记录需求、基准 SHA（可引用 A1 快照，V55）和权限模式。Pi 节点按项目和仓库领取任务，从已授权文件生成独立任务工作树，回传计划、审批、内容摘要、差异和状态。创建 PR 时，中控核对基准提交和文件摘要，再用 GitHub API 创建任务分支与 PR。 | 模型地址、凭据文件、文件清单和强制审批项由节点策略指定（项目级模型网关 B1 另在独立分支推进）。任务进入 `ready_for_review` 后仍需另行测试。真实模型端点效果待测。[编码节点](../../worker/README.md) · [仓库契约](../openapi/openapi-repository.json) |
| 4. 实际测试、合并重测与制品（A3/A4） | Go Agent 在已认证的 WSS 通道报告能力、接收含项目、作业号、仓库与可选快照（V54）的信封；非 root 离线沙箱检出固定提交并回传日志与持久终态。管理员配置 `merge-build-policy` 后，已登记 PR 合并按账本幂等派发一次重测（V58）。 | 合并重测策略与只读发布溯源（`provenance`）已在中控 H2 夹具验证；真实 GitHub 合并确认、V58 隔离 MySQL IT 与双机自动出包待验收。[作业协议](../protocol/node-jobs-v1.md) |
| 5. 提升、部署与中间件恢复（A4/B2） | 中控按项目、环境、服务记录发布意图和代次；Linux 执行器认领后核验 SHA-256 与分离签名、切换版本并回传探针回执；只读 `provenance` 接口可反查制品、作业、快照与合并 PR（V58）。中间件备份与恢复已接入中控账本与 `middleware.ops.v1` 协议（V57）。 | 生产提升要求管理员授权、真实构建节点来源与测试环境同服务健康记录，不自动切生产。B2 中控协议/账本已完成单测，真实 PostgreSQL/Redis/RabbitMQ 经中控 API 派发演练待验收。[发布执行器](../../deploy/release/README.md) · [中间件管理](../../deploy/middleware/README.md) |

## 中控如何保留证据

- **工程状态。** Spring Boot 模块化单体在 MySQL 保存项目、成员、节点分配、作业、编码任务事件、工作区会话、制品来源、发布代次与回执。制品字节在独立持久目录，数据库保存引用和摘要。作业在启用 RabbitMQ 时通过事务 Outbox 唤醒调度；节点定期协商与数据库中保存的状态支持重连对账。节点不能确认执行效果时应保留原作业并核实。[作业契约](../openapi/openapi-job.json) · [发布契约](../openapi/openapi-release.json)
- **身份与网络。** 用户使用平台登录或已配置的企业 OIDC 登录。工程读写按项目成员、角色及环境节点分配校验。企业多项目部署应在所有中控开启 `PROJECT_ISOLATION_ENABLED=true`，此时旧全局服务器、指标、告警、AI 和 Monitor Ticket 接口限平台管理员。节点可用一次性注册令牌接入，SSH 配置保留给需要维护旧服务器的安装。工作区会话、Agent 凭据、GitHub App 私钥、模型凭据和业务发布签名由对应组件使用。[项目契约](../openapi/openapi-project.json) · [企业 OIDC](../ops-manual/企业OIDC登录.md)
- **监控与维护。** 原 Android 和监控客户端继续通过 REST、一次性 Monitor Ticket 和 `/ws/monitor` 订阅指标、告警或开启终端。Go Agent 的 `/ws/agent` 同时保留心跳、指标 ACK、PTY 和受限命令。Spring AI 的诊断和命令模板有自己的开关与审批。项目运维 API 将告警关联到受影响节点、附近发布和当时的健康版本，人员核实后可记录原因、申请回滚或从该版本发起代码修复。[监控协议](../protocol/websocket-protocol.md) · [RabbitMQ 拓扑](../protocol/rabbitmq-topology-v1.md) · [工程运维契约](../openapi/openapi-operations.json)
- **安装与灾备。** 中控可通过 systemd 与 Nginx 安装，或使用 Compose 提供的平台基础服务。当前 Java 21、Spring Boot 3.4.13、Go 1.23 基线由构建文件固定。共享 Redis 支撑多实例 Monitor Ticket、登出和限流等状态，工程节点连接归属另由共享 MySQL 管理。灾备需要一并恢复数据库、制品字节和密钥材料，在恢复模式中对账后再开放新派发。[后端构建](../../server/pom.xml) · [Compose 配置](../../docker-compose.yml) · [中控灾备](../../deploy/recovery/README.md)

## 怎样验证这些环节

| 验收入口 | 已观测结果 | 还需在哪种环境复验 |
|---|---|---|
| [GitHub App 协议](../logs/20261112-GitHub-App协议验收.md)与[Pi 编码](../logs/20261112-编码任务端到端验收.md) | 回环 GitHub 服务验证建仓、导入、PR、HMAC 去重及重试。真实 Pi SDK 在模拟模型响应下经中控完成审批、改动及差异记录，保留人工未提交内容。 | 企业 App 和模型端点，从新建及导入各跑一次订单需求，核对远端实际合并 SHA。 |
| [浏览器云 IDE](../logs/20261112-浏览器云IDE双机验收.md) | x86 中控和 ARM64 code-server 经临时私网映射运行，Edge 保存、休眠恢复和集成终端测试均有记录。撤权后两个 WebSocket 关闭，旧会话返回 401。 | 企业 DNS、正式 TLS、工作区网关路由及并发容量。 |
| [节点作业](../logs/20261112-中控与内网节点作业双机验收.md)与[跨 JVM 接管](../logs/20261112-中控跨JVM作业接管.md) | 作业 REST 已通过脚本和临时 Edge 客户端提交固定 SHA，后续可直接复跑 API 用例。回执丢失并切换 JVM 后，节点只有一次真实执行标记。构建节点的静态包在上传确认丢失后重送，制品 ID、摘要和来源可追溯。 | 两个 JVM 在同一中控主机，跨物理控制机、共享制品存储、负载均衡和网络分区仍需独立演练。 |
| [签名发布](../logs/20261112-签名静态制品发布双机验收.md)与[业务数据恢复](../../deploy/middleware/verification.md) | 静态制品以同一摘要通过测试、生产发布。坏版本恢复和显式回滚均核验了活动页面。中间件恢复演练另有事务、键值、TTL 和消息核对。 | 测试和生产节点身份位于同一 ARM64 主机。多机发布、Java 服务与后台消费者切换、应用回退后的订单数据兼容须使用真实拓扑验收。 |

安装命令、接口列表和阶段验收结果分别见[发行手册](../ops-manual/发行候选版构建与核验.md)、[OpenAPI 索引](../openapi/README.md)和[实施验证记录](../logs/20261112-企业平台实施与验证.md)。
