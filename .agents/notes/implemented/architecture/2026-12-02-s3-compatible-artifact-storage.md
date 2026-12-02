# Agent 笔记：制品存储支持 S3 与华为云 OBS 兼容后端

状态：已实现

## 先说结论

中控制品存储以前只支持本机目录，多实例部署时无法共享制品字节，也无法直接对接华为云 OBS 等云对象存储。现在 `ArtifactFiles` 通过 `cloide.artifacts.storage` 支持 `local`（默认）和 `s3` 两种后端，协议层使用 JDK 21 原生 `HttpClient` 实现 AWS Signature Version 4（AWS4-HMAC-SHA256，对象存储通用签名协议），集中放在 `cloide.server.client.storage`。默认配置与既有本地部署、单元测试完全兼容；真实云桶与华为云 OBS 端点仍需在具备实际凭据后通过自检脚本完成现场验收。

## 问题

`ArtifactFiles` 原本把内容寻址的制品字节直接写入本地目录 `./data/artifacts`。单机部署时可用，但存在两个限制：第一，多实例中控无法共享同一份制品字节；第二，企业或华为云环境希望把大体积制品交由 OBS 等托管对象存储持久化，而中控数据库继续只保留元数据与 SHA-256 摘要。同时，如果直接引入重型云厂商 SDK，会给发行候选包的 `licenses/audit.json` 引入大量传递依赖，也会把中控绑死在单一云厂商上。

## 决策

在 `server/src/main/java/cloide/server/client/storage/` 新建客户端封装层：

- `S3ObjectStorageConfig` 负责启动期配置校验（fail-closed）：当 `cloide.artifacts.storage=s3` 时，要求 `endpoint`、`region`、`bucket`、`access-key`、`secret-key` 全部非空，默认强制 HTTPS（只有显式开启 `allow-insecure-http=true` 才允许 HTTP 回环或受控内网联调），校验桶名与前缀防路径穿越，并在 `toString()` 中隐藏密钥。
- `S3CompatibleObjectClient` 使用 JDK 21 `HttpClient` 实现 `HEAD` / `PUT` / `GET` 与 AWS Signature V4，支持虚拟托管风格（`path-style=false`，适配华为云 OBS S3 兼容端点）和路径风格（`path-style=true`，适配 MinIO 与回环夹具），禁用重定向并带显式连接/请求超时。
- `ArtifactFiles` 保留既有 `(String directory, long maxBytes)` 本地构造器，同时新增 Spring 注入构造器按 `cloide.artifacts.storage` 分派：
  - `put` 先把输入流落入临时暂存文件并同步计算 SHA-256 与体积上限，确认一致后再检查远端对象是否存在；若远端已存在，执行一次回读校验防止静默复用已被篡改的远端对象；最后在 `finally` 中删除暂存文件。
  - `open` 先从远端下载到暂存文件并校验字节数与 SHA-256，不匹配直接删除暂存文件并抛出 `RESOURCE_CONFLICT`；校验通过后返回关闭即删临时文件的输入流资源。

### 正确做法

- 默认单机与本地测试保持 `CLOIDE_ARTIFACTS_STORAGE=local`。
- 对接华为云 OBS 时设置 `CLOIDE_ARTIFACTS_STORAGE=s3`、`CLOIDE_ARTIFACTS_S3_ENDPOINT=https://obs.<region>.myhuaweicloud.com`、`CLOIDE_ARTIFACTS_S3_PATH_STYLE=false`、`CLOIDE_ARTIFACTS_S3_ALLOW_INSECURE_HTTP=false`，先用 `scripts/api-test/verify-obs-artifacts.py` 验通再切入中控。
- 对象存储协议扩展或错误处理只改 `cloide.server.client.storage`，不要在 `module/release/` 业务服务中直接拼装 HTTP 或签名头。

### 不要这样做

- 不要在 `application.yml`、`.env.example`、测试用例或日志中写入真实 AK/SK 或生产桶地址。
- 不要在未校验 SHA-256 前就把远端对象流直接透传给下载调用方，否则远端对象损坏会在传输中途才暴露。
- 不要把本地回环测试通过写成“已完成真实华为云 OBS 验收”。

## 考虑过的备选方案

### 备选方案一：引入华为云 OBS 官方 Java SDK（`esdk-obs-java`）

官方 SDK 覆盖分段上传、生命周期管理等完整特性，接入华为云 OBS 直观。但它会将后端耦合到华为云专有协议，并且引入多组传递依赖增加发行候选包许可核查负担；中控当前只需要受控体积（默认 128 MiB）的内容寻址 `HEAD`/`PUT`/`GET`，因此未采用。

### 备选方案二：引入 AWS SDK for Java v2（`software.amazon.awssdk:s3`）

AWS SDK v2 同样兼容 S3/OBS，但体积大、传递依赖多，会显著拉大中控 JAR 体积与 `licenses/audit.json` 核查清单。对于只需三个基础对象操作且已有明确 SHA-256 流式边界的场景，纯 JDK 21 SigV4 实现更轻量可控，因此未采用。

## 后果

- 收益：零新增 Maven 依赖、零 Flyway 改动、兼容华为云 OBS/MinIO/AWS S3、本地与对象存储共享同一 SHA-256 防篡改语义。
- 代价：当前仅实现单次 `PUT`（上限由 `cloide.artifacts.max-bytes` 控制，默认 128 MiB），不包含 S3 Multipart 分片上传；读取时需经本机暂存目录校验摘要，节点磁盘需预留单份制品大小的暂存空间。
- 需要重新评估的触发条件：若未来制品单包上限超过 512 MiB 或需要直链预签名下载，再考虑补充 Multipart Upload 或引入成熟 S3 SDK。

## 验证

- `cd server && ./mvnw -B -ntp -Dtest=S3CompatibleObjectClientTests,ArtifactFilesS3Tests,ReleaseServiceTests test`
- `cd server && ./mvnw -B -ntp test`
- `python scripts/api-test/verify-obs-artifacts.py --self-test`
- `python scripts/api-test/verify-huawei-maas.py --self-test`
- `node .agents/skills/hwict-notes/scripts/verify-agent-notes.mjs`

## 适用范围

- `server/src/main/java/cloide/server/client/storage/`
- `server/src/main/java/cloide/server/module/release/ArtifactFiles.java`
- `server/src/main/resources/application.yml`
- `scripts/api-test/verify-obs-artifacts.py`
- `scripts/api-test/verify-huawei-maas.py`
- `docs/tech-summary/deployment-options.md`
