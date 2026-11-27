# ADR-24：三套环境编排、优雅停机与分层健康探针

- 状态：已采纳（P32）
- 日期：2026-11-27
- 分支：feature/springai-alibaba-agent-main
- 关联：P27（可观测）、P31（SLO/优先级队列）、P30（多租户）、P28（模型池）

## 1. 背景

P26–P31 已具备双编排引擎、模型池路由、难例挖掘、多租户与 SLO 管控，但运行形态仍是「本机单进程 + 手工 PowerShell 启动」：

1. 只有根目录一份开发态 `docker-compose.yml`（7 个中间件容器），应用三服务靠手工 `java -jar` 启动；
2. 无 CPU/内存硬限制，AI 相关组件与姊妹项目争抢 7.6GiB 宿主内存；
3. 中间件端口全部映射到宿主，存在跨项目误连风险；
4. 无容器镜像、无健康探针、无启动自检，进程挂了只能看日志；
5. 停机直接 kill JVM，SSE 长连接被硬断、在途请求丢失、Nacos 注册残留；
6. 日志是单行文本，无 traceId/tenantId/engine 结构化字段，无法直接被 Loki/ELK 采集。

P32 的目标是在**不改业务主逻辑**的前提下，把「能跑」升级为「可部署、可观测、可回退」。

## 2. 决策

### 2.1 三套独立 Compose，而不是一份 compose + profile 叠加

采纳 `deploy/compose/docker-compose.{prod,gray,dev}.yml` 三份**完整**编排，各自带 `.env.{env}`（仓库只提交 `.env.{env}.example`，实际凭据文件按 `.gitignore` 排除）：

- project name 分别为 `rag-agent-prod-env`、`rag-agent-gray`、`rag-agent-dev`，网络 `rag-agent-{env}-net`，命名卷 `rag-agent-{env}-*`，互不重叠；
- **prod 项目名特意加 `-env`**：根目录基线 `docker-compose.yml` 的项目名是 `rag-agent-prod`，同名会让 `docker compose up` 接管并重建基线容器。P32 验证期曾因此把基线 `rag-mysql` 重建为空库（已即时恢复原卷并核对数据），随后固定为 `rag-agent-prod-env` 并写入部署指南 §3 的禁止项；
- prod 仅暴露 gateway `18180`，MySQL/Redis/MinIO/Milvus/RabbitMQ/Seata/Nacos/Prometheus/Grafana 全部只在容器网络内；
- gray 暴露 gateway `18190` 与中间件调试端口；dev 暴露 `18180/18181/18182` 与中间件端口，用于本机联调；
- 每套编排自带 Nacos 容器与独立数据卷，配置集天然隔离，prod 不会加载 dev 的 DataId。

**理由**：profile 叠加只能解决「同一编排不同参数」，无法解决「prod 不允许暴露中间件端口」这类结构差异；三份文件可分别 review、分别回滚，代价是重复，用 `.env.{env}` 收敛差异。

**没有动根目录 `docker-compose.yml`**：它是当前 7 容器的运行基线（P6/P7 交付），P32 只新增 `deploy/` 下的生产编排，避免一次提交同时改运行态与交付物。

### 2.2 资源硬限制（deploy.resources.limits）

每个服务都设置 `cpus` 与 `memory`，JVM 用 `-XX:MaxRAMPercentage=75` 跟随容器 limit，避免堆外内存把容器打爆。

| 服务 | dev/gray limit | prod limit |
| --- | --- | --- |
| gateway | 1.0 CPU / 1024m | 2.0 CPU / 2048m |
| agent-service | 1.0 CPU / 1024m | 2.0 CPU / 1536m |
| rag-kb | 1.0 CPU / 1024m | 2.0 CPU / 2048m |
| mysql | 0.5 CPU / 768m | 1.0 CPU / 1536m |
| milvus | 2.0 CPU / 1536m | 2.0 CPU / 2048m |
| nacos | 1.0 CPU / 768m | 1.0 CPU / 1024m |
| 其余中间件 | 0.25–1.0 CPU / 256–512m | 同左或更高 |

### 2.3 优雅停机：SIGTERM → 排空 → 注销 → 退出

`GracefulShutdownManager` 维护 `RUNNING → DRAINING → TERMINATED` 状态机，收到 SIGTERM（容器内 JVM shutdown hook）或内部 `POST /api/ops/deploy/drain` 后按固定顺序执行：

1. `stop-new-sse`：`GracefulSseRegistry.beginShutdown()` 置 draining，`AgentStreamService.open()` 直接拒绝新 SSE；
2. `drain-sse`：向所有活跃 SSE 发送 `completion` 帧（`finishReason=server_shutdown`）并 `complete()`，超时 `sse-close-timeout-ms` 强断；
3. `stop-mq-consumers`：`RabbitListenerEndpointRegistry.stop()`，停止拉取新审批任务；
4. `stop-thread-pools`：`SloThreadPoolManager.shutdown()` + `SlowQuerySampler.shutdown()`，等待在途任务；
5. `deregister-nacos`：`NacosAutoServiceRegistration.stop()`，先摘流量再退出；
6. `drain-inflight`：轮询在途请求计数，直到 0 或 `drain-timeout-seconds` 超时；
7. 关闭 Spring 上下文，`System.exit(0)`。

`GracefulShutdownFilter`（`HIGHEST_PRECEDENCE`）在 DRAINING 期间对非 `/actuator/**`、`/api/ops/**`、`/api/health`、`/error` 返回 HTTP 503 + `Retry-After: 5`，错误码 `5030`。

**Windows 偏差**：宿主没有 POSIX SIGTERM，本地验证用 `POST /api/ops/deploy/drain` 触发同一状态机；容器内 `docker stop` 走 JVM shutdown hook，路径一致。

### 2.4 分层探针：startup / liveness / readiness

`/actuator/health` 下新增三个 group：

| 探针 | 组成 | 语义 |
| --- | --- | --- |
| startup | `startupProbe` | 启动自检是否完成且通过；未完成返回 DOWN(`running`)，失败 DOWN(`failed`) |
| liveness | `livenessState,ping` | 进程是否活着；**不依赖外部中间件**，避免中间件抖动导致重启风暴 |
| readiness | `readinessState,db,redis,rag,ping` | 是否可接流量；`rag` 聚合自检结果（MySQL/Redis/Milvus/MinIO/RabbitMQ/Nacos/Flyway/配置） |

`StartupPreCheckService` 监听 `ApplicationReadyEvent`，`DependencyProber.probeAll()` 顺序探测 8 项，每项独立 `orTimeout(3s)` + try/catch，任何一项 DOWN 都不会阻塞其他项。`fail-fast=true` 时抛 `IllegalStateException` 让进程退出（配合 compose `restart: unless-stopped` 形成失败重启）；`fail-fast=false` 时仅 readiness DOWN，便于灰度排障。

### 2.5 脚本用 PowerShell 而非 Bash

项目全局约束「Bash 禁用」，P30 的交接文档已明确 Windows11 + PowerShell。因此 `deploy/reset-env/backup/restore/import-nacos-config` 全部 `.ps1`：

- `deploy.ps1` 幂等：`up/down/ps/logs/restart`，`-Build` 可选重建，`-Services` 可只操作部分服务；缺 `.env.{env}` 时提示从 `.env.{env}.example` 复制；
- `reset-env.ps1`：默认删容器+网络+卷，`-KeepData` 保留卷，`-DryRun` 只打印，删卷前逐名校验前缀 `rag-agent-{env}-`；
- `backup.ps1`：mysqldump 全库 + 每个命名卷 `tar.gz` + compose/env/prometheus/Nacos 模板副本 + `manifest.json`（SHA-256、镜像、卷清单）；卷以 `:ro` 挂载，不影响运行；
- `restore.ps1`：校验 manifest 与环境一致性 → SHA-256 校验 → down → 恢复卷 → 只启动 MySQL 导入 → 全栈 up；默认要求输入 `RESET`；
- `import-nacos-config.ps1`：把 `deploy/nacos-templates/rag-{env}.yaml` 发布到 `rag-gateway.yaml`/`rag-agent.yaml`/`rag-kb.yaml`，发布后回读校验。

### 2.6 容器 JSON 日志

`MaskedJsonEncoder` 继承 Logback `JsonEncoder`，用动态代理包装 `ILoggingEvent` 的 `getFormattedMessage()/getMessage()`，复用 P30 的 `SensitiveMasker`，保证**结构化日志同样脱敏**。

- profile `prod/gray/dev/container`：stdout JSON + 文件 JSON；
- 文件 `SizeAndTimeBasedRollingPolicy`：`maxFileSize=100MB`、`maxHistory=10`、`totalSizeCap=2GB`；
- 字段：timestamp/level/thread/logger/mdc/message/stack_trace；MDC 含 `traceId/tenant_id/engine/model`；
- 默认 profile（本地手工 `java -jar`）：保持原文本格式，零变化。

## 3. 组件与代码位置

| 组件 | 路径 |
| --- | --- |
| 配置绑定 | `backend/gateway-service/src/main/java/com/rag/gateway/ops/DeployProperties.java` |
| 依赖探测 | `.../ops/DependencyProber.java`、`ProbeResult.java` |
| 启动自检 | `.../ops/StartupPreCheckService.java`、`StartupProbeHealthIndicator.java`、`RagHealthIndicator.java` |
| 优雅停机 | `.../ops/GracefulShutdownManager.java`、`GracefulShutdownFilter.java` |
| SSE 注册表 | `backend/gateway-service/src/main/java/com/rag/gateway/stream/GracefulSseRegistry.java` |
| 运维入口 | `.../ops/OpsController.java`（`GET /api/ops/deploy/status`、`POST /api/ops/deploy/drain`） |
| JSON 日志 | `backend/common-core/src/main/java/com/rag/common/log/MaskedJsonEncoder.java` |
| 编排 | `deploy/compose/docker-compose.{prod,gray,dev}.yml`、`.env.{env}`、`prometheus/` |
| 镜像 | `deploy/docker/Dockerfile.{gateway,agent,rag}`、`.dockerignore` |
| Nacos 模板 | `deploy/nacos-templates/rag-{prod,gray,dev}.yaml` |
| 脚本 | `deploy/scripts/{deploy,reset-env,backup,restore,import-nacos-config}.ps1` |

## 4. 配置键（rag.deploy.*）

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `rag.deploy.startup-check.enabled` | true | 启动自检总开关，关闭即回退 P31 行为 |
| `rag.deploy.startup-check.fail-fast` | false | 自检失败是否拒绝启动 |
| `rag.deploy.startup-check.timeout-ms` | 3000 | 单项探测超时 |
| `rag.deploy.startup-check.flyway-expected-version` | 空 | 期望 Flyway 最新版本，空则不校验 |
| `rag.deploy.startup-check.fail-on-database-down` | false | 数据库 DOWN 是否拒绝启动 |
| `rag.deploy.graceful-shutdown.enabled` | true | 优雅停机总开关 |
| `rag.deploy.graceful-shutdown.drain-timeout-seconds` | 30 | 在途请求排空上限 |
| `rag.deploy.graceful-shutdown.sse-close-timeout-ms` | 1000 | SSE close 帧发送上限 |
| `rag.deploy.graceful-shutdown.mq-stop-timeout-ms` | 5000 | MQ 消费者停止上限 |
| `rag.deploy.graceful-shutdown.pool-terminate-timeout-ms` | 5000 | 线程池终止上限 |
| `rag.deploy.graceful-shutdown.deregister` | true | 是否注销 Nacos |
| `rag.deploy.dependency.rabbit-host/port` | 127.0.0.1 / 25672 | RabbitMQ 探针（宿主映射端口） |
| `rag.deploy.dependency.nacos-addr` | 空 | Nacos 探针地址，空则跳过 |
| `rag.deploy.dependency.cache-ttl-ms` | 5000 | readiness 聚合缓存 |

## 5. 回滚

1. **软回滚（不改代码）**：`rag.deploy.startup-check.enabled=false` 恢复「无自检直接就绪」；`rag.deploy.graceful-shutdown.enabled=false` 恢复「kill 即退」。
2. **编排回滚**：`deploy.ps1 -Env dev -Action down` 后回到根 `docker-compose.yml` + 手工 `java -jar` 的 P31 运行态。
3. **代码回滚**：`git revert <P32 commit>`；新增类全部集中于 `com.rag.gateway.ops`、`com.rag.gateway.stream.GracefulSseRegistry`、`com.rag.common.log`，不触碰 P26–P31 业务逻辑。
4. **数据回滚**：`restore.ps1 -BackupPath <备份>`。

## 6. 风险与未覆盖项

1. **宿主资源**：7.6GiB 内存 + 姊妹项目并发，prod 全栈（12 服务）不适合在本机实跑；P32 门禁①以 `docker compose config` 静态断言为主，运行时探针/停机/日志在 dev 单进程网关上取证。
2. **镜像构建未在门禁内执行**：Dockerfile 采用多阶段 Maven 构建，首次构建需联网拉依赖；本机已有 fat jar，生产构建建议在 CI 或 `-Build` 时执行。
3. **Nacos 命名空间**：三套环境用独立 Nacos 容器隔离；若未来共用 Nacos，需要预先创建 namespace，脚本 `-Namespace` 只负责写入，不负责建 namespace。
4. **Windows 无 SIGTERM**：容器内 `docker stop` 会走 JVM hook，但本机 `Stop-Process` 是强杀，不触发优雅停机；本机验证必须用 `/api/ops/deploy/drain`。
5. **JSON 日志轮转**：100MB×10 的轮转配置已在 logback 生效，门禁只验证 JSON 结构与 MDC 字段，未生成 100MB 日志验证滚动。

## 7. 验证记录

P32 门禁①–⑦全部通过（2026-11-27，Windows 11 + Docker Desktop）。详细命令与原始输出见 `docs/production-deploy-guide.md` §11。

| 门禁 | 结论 | 关键证据 |
| --- | --- | --- |
| ① 三套编排隔离 | PASS | 三套 `compose config --quiet` exit=0；prod 项目 `rag-agent-prod-env`、12 服务/12 资源限制、仅 gateway 18180 暴露；gray/dev 各 12 服务，端口与项目名互不重叠，且均不等于基线 `rag-agent-prod` |
| ② 启动自检与分层探针 | PASS | 正常实例 8 项探测全 UP（350ms，flyway=18）；RabbitMQ 断开实例 startup DOWN、readiness DOWN 且 `down=["rabbitmq"]`，恢复后约 9s 自动回 UP；`fail-fast=true` 与 Flyway=99 两实例均 exit 1 并落 JSON 错误 |
| ③ 优雅停机 | PASS | 活跃 SSE=1 时 drain：收到 `finishReason=server_shutdown` completion 帧，新请求 503；6 步耗时 0/4/1832/511/21/0ms，`activeLeft=0` |
| ④ JSON 日志 | PASS | 逐行 JSON，含 `mdc.traceId/tenant_id/model-provider/route-status/model-id/engine-mode`；100MB×10 轮转配置生效（未造 100MB 实测滚动） |
| ⑤ 部署/备份/恢复/重置 | PASS | prod 编排实测：backup 37KB SQL + 5.8MB 卷包 + manifest SHA-256；reset 删卷；restore 校验→恢复→导入→`p32_marker` 命中；`-KeepData` 保留卷；篡改备份被拒（exit=1） |
| ⑥ 存量零回归 | PASS | `mvn -B -o test` **1206 tests / 0 failures / 0 errors**（基线 1186 + 新增 20） |
| ⑦ 双引擎 E2E | PASS | `e2e-agent-engine.ps1 -SkipDemo` spring-ai-alibaba 10/10、self-built 10/10，pid 12932 未重启，Nacos 原配置已恢复；`e2e-demo.ps1` 10/10 |

验证期发现并修复的真实缺陷：

1. `DeployProperties` 缺 `@Component` 导致 `GracefulShutdownManager` 启动失败（已补）；
2. prod compose 项目名与基线冲突，重建了基线 MySQL（已恢复数据并改名 `rag-agent-prod-env`）；
3. `reset-env.ps1` 删除卷前的前缀校验、`restore.ps1` 的 SHA-256 校验均由篡改备份用例验证；
4. `GracefulSseRegistry` 原名与 P5-A 的 `SseSessionRegistry` Bean 名冲突，已改名（旧类未动）。
5. `GracefulShutdownManagerTest` 触发真实异步停机，`System.exit(0)` 会终止 Surefire 进程（forkCount=0），表现为测试在 `RagHealthIndicatorTest` 处静默中断；已抽出 `setExitAction` 测试钩子，生产仍走 `System.exit`。
