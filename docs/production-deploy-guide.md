# 生产部署指南（P32）

> 适用：企业私有知识库 Agent（gateway / agent / rag-kb 三服务 + 七个中间件）。
> 分支：feature/springai-alibaba-agent-main；基线：P31（commit f468136）。
> 约束：Windows 宿主，命令统一 PowerShell 7（`pwsh`），禁止 Bash。

## 1. 交付物地图

| 路径 | 作用 |
| --- | --- |
| `deploy/compose/docker-compose.prod.yml` | 生产编排：仅 gateway 暴露宿主端口 18180 |
| `deploy/compose/docker-compose.gray.yml` | 灰度编排：gateway 18190，中间件端口用于排查 |
| `deploy/compose/docker-compose.dev.yml` | 开发编排：gateway 18180 / agent 18181 / kb 18182 |
| `deploy/compose/.env.{prod,gray,dev}.example` | 各环境凭据/镜像 tag 模板；复制为 `.env.{env}` 并填真实值（实际 `.env.*` 已被 `.gitignore` 排除，不入库） |
| `deploy/compose/prometheus/prometheus.{env}.yml` | 各环境抓取配置（gateway/agent/kb） |
| `deploy/docker/Dockerfile.{gateway,agent,rag}` | 多阶段构建镜像 |
| `deploy/nacos-templates/rag-{env}.yaml` | 三套环境 Nacos 全量配置模板 |
| `deploy/scripts/*.ps1` | 部署、重置、备份、恢复、Nacos 导入 |
| `backend/gateway-service/src/main/resources/application-{dev,gray,prod}.yml` | profile 覆盖 |

## 2. 前置条件

- Docker Desktop（Linux 容器），Compose v2；
- JDK 17 + Maven 3.9（本机构建）；
- PowerShell 7（`pwsh`）；
- 宿主机可访问 Ollama（默认 `http://host.docker.internal:11434/v1`）；
- 空闲端口：prod `18180`；gray `18190` + 中间件调试端口；dev `18180/18181/18182` + 中间件端口。

首次部署先准备环境变量文件（三个环境各一份）：

```powershell
Copy-Item deploy/compose/.env.prod.example deploy/compose/.env.prod
# 编辑 .env.prod，替换所有 CHANGE_ME_*；NACOS_AUTH_TOKEN 需 Base64 且解码后 >=32 字节
```

缺少 `.env.{env}` 时 `deploy.ps1` 会直接报错并提示复制模板。

## 3. 构建镜像

```powershell
# 方式一：本机已有 fat jar，直接构建（推荐，构建上下文为仓库根）
docker build -f deploy/docker/Dockerfile.gateway -t rag-agent/gateway:1.0.0 .
docker build -f deploy/docker/Dockerfile.agent   -t rag-agent/agent:1.0.0 .
docker build -f deploy/docker/Dockerfile.rag     -t rag-agent/rag:1.0.0 .

# 方式二：由 compose 构建（首次需联网下载 Maven 依赖）
pwsh deploy/scripts/deploy.ps1 -Env dev -Action up -Build
```

镜像约定：`${RAG_IMAGE_PREFIX:-rag-agent}/gateway|agent|rag:${RAG_IMAGE_TAG:-1.0.0}`，与 `.env.{env}` 一致。

三套编排的 Compose 项目名分别为 `rag-agent-prod-env`、`rag-agent-gray`、`rag-agent-dev`，与仓库根基线 `docker-compose.yml` 的项目名 `rag-agent-prod` **故意不同**：同名会让 `docker compose up` 接管并重建基线容器（P32 验证期曾把基线 `rag-mysql` 重建为空库，已即时恢复）。禁止把 prod 项目名改回 `rag-agent-prod`；日常操作统一走 `deploy.ps1`，它固定了 `-f` 与 `--env-file`。

> 注意：agent/rag 必须使用 `-exec.jar`（瘦 jar 无 `Main-Class`），Dockerfile 已固定。

## 4. 配置 Nacos

三套环境各自启动独立 Nacos 容器（`rag-{env}-nacos`，数据卷 `rag-agent-{env}-nacos-data`），配置集天然隔离。

```powershell
# 1) 先拉起 Nacos（dev 示例）
docker compose -f deploy/compose/docker-compose.dev.yml --env-file deploy/compose/.env.dev up -d rag-nacos

# 2) 导入模板（发布 rag-gateway.yaml / rag-agent.yaml / rag-kb.yaml 并回读校验）
pwsh deploy/scripts/import-nacos-config.ps1 -Env dev -BaseUrl http://127.0.0.1:18848

# 3) 控制台确认（Nacos 3.x）
#    http://127.0.0.1:18848/nacos  （或控制台端口 18849）
```

模板内容覆盖 P26–P31 全部 `rag.*` 键：双引擎、模型池路由、SLO、多租户配额/脱敏、挖掘、部署自检与优雅停机。prod 模板 `fail-fast=true`、`fail-on-database-down=true`、配额与 QPS 为 dev 的 10 倍。

> 共用同一 Nacos 时：先用控制台创建 namespace `rag-prod/rag-gray/rag-dev`，再执行 `-Namespace rag-prod`。

## 5. 部署与日常操作

```powershell
pwsh deploy/scripts/deploy.ps1 -Env prod -Action up        # 拉起（幂等）
pwsh deploy/scripts/deploy.ps1 -Env prod -Action ps        # 查看状态
pwsh deploy/scripts/deploy.ps1 -Env prod -Action logs      # 最近 200 行
pwsh deploy/scripts/deploy.ps1 -Env prod -Action restart
pwsh deploy/scripts/deploy.ps1 -Env prod -Action down

# 只操作部分服务（资源紧张 / 单中间件演练）
pwsh deploy/scripts/deploy.ps1 -Env prod -Action up -Services rag-mysql
```

`deploy.ps1` 与 `restore.ps1` 的 `-Services` 会追加到 `up`/`build` 命令末尾；不传则操作全栈。

启动顺序由 `depends_on: service_healthy` 保证：MySQL/Redis/MinIO/Milvus/RabbitMQ/Seata/Nacos 就绪后才启动 gateway/agent/kb；应用自身 `/actuator/health/readiness` 作为容器健康检查。

## 6. 健康探针与就绪语义

| 端点 | 用途 | 失败含义 |
| --- | --- | --- |
| `/actuator/health/liveness` | 容器存活探针 | 进程卡死，可重启 |
| `/actuator/health/readiness` | 是否接流量 | 依赖不可用或自检失败，摘流量 |
| `/actuator/health/startup` | 启动自检 | `running`/`failed`/`passed`/`disabled` |
| `/api/ops/deploy/status` | 自检 + 停机状态 | 运维排查 |

```powershell
curl.exe -s http://127.0.0.1:18180/actuator/health/readiness
curl.exe -s http://127.0.0.1:18180/actuator/health/startup
curl.exe -s -H "X-Internal-Token: rag-internal-2026" http://127.0.0.1:18180/api/ops/deploy/status
```

启动自检项（任一 DOWN 则 readiness DOWN）：

1. MySQL（`SELECT 1`）；2. Redis（`PING`）；3. Milvus（`health`）；4. MinIO（`bucketExists`）；
5. RabbitMQ（TCP）；6. Nacos（TCP）；7. Flyway（最新成功版本 vs `flyway-expected-version`、失败迁移数）；8. 配置完整性（datasource/redis/ai.bridge.base-url）。

prod：`fail-fast=true`，自检失败进程退出并由 `restart: unless-stopped` 重试；gray/dev：仅 readiness DOWN，进程保留用于排障。

## 7. 优雅停机

```powershell
# 容器：docker stop 会发 SIGTERM，JVM shutdown hook 走同一流程
docker stop rag-prod-gateway

# 本机单进程 / 无 SIGTERM 环境：显式触发排空
curl.exe -s -X POST -H "X-Internal-Token: rag-internal-2026" http://127.0.0.1:18180/api/ops/deploy/drain
```

顺序：拒绝新 SSE → 给活跃 SSE 发 `finishReason=server_shutdown` 的 completion 帧 → 停 MQ 消费者 → 停 SLO/慢查询线程池 → 注销 Nacos → 排空在途请求（最长 `drain-timeout-seconds=30`）→ 退出。DRAINING 期间普通请求返回 `503 / code=5030`。

## 8. 备份、恢复、重置

```powershell
# 备份（MySQL 全库 + 12 个命名卷 + 编排/配置 + SHA-256 manifest）
pwsh deploy/scripts/backup.ps1 -Env prod
# 产出 backups/p32-prod-yyyyMMdd-HHmmss/

# 恢复（默认要求输入 RESET；先校验 manifest 与环境）
pwsh deploy/scripts/restore.ps1 -Env prod -BackupPath backups/p32-prod-20261127-120000

# 只恢复并拉起部分服务（演练/单库恢复）
pwsh deploy/scripts/restore.ps1 -Env prod -BackupPath backups/p32-prod-20261127-120000 -Force -Services rag-mysql

# 多个服务：逗号分隔（-File 外部调用）或数组（进程内调用）都可以
pwsh deploy/scripts/restore.ps1 -Env prod -BackupPath backups/p32-prod-20261127-120000 -Force -Services rag-mysql,rag-redis
& ./deploy/scripts/restore.ps1 -Env prod -BackupPath backups/p32-prod-20261127-120000 -Force -Services @("rag-mysql", "rag-redis")

# 先预览将启动哪些服务（DryRun 只校验 manifest 并打印，不动容器）
pwsh deploy/scripts/restore.ps1 -Env prod -BackupPath backups/p32-prod-20261127-120000 -DryRun -Services rag-mysql,rag-redis

# 重置（默认删卷；-KeepData 保留数据；-DryRun 预览）
pwsh deploy/scripts/reset-env.ps1 -Env dev -DryRun
pwsh deploy/scripts/reset-env.ps1 -Env dev -KeepData
```

`-Services` 会按逗号拆分并去掉空白项，两种调用形态等价；不传则启动全栈。`DryRun` 输出里的 `services=` 就是最终传给 `docker compose up -d` 的列表。

## 9. 日志采集

- profile `prod/gray/dev/container`：stdout JSON（`docker logs`/Loki 直接采集）+ 文件 JSON 到 `/app/logs`；
- 文件轮转：单文件 100MB、保留 10 个、总上限 2GB；卷 `rag-agent-{env}-logs` 可挂给 Promtail/Filebeat；
- MDC 字段：`traceId`、`tenant_id`、`engine`、`model`，脱敏由 `SensitiveMasker` 在编码前完成；
- 兼容 Loki：JSON 行即日志正文，`mdc.tenant_id` 等作为结构化元数据。

## 10. 故障排查

| 现象 | 排查 |
| --- | --- |
| readiness DOWN | `GET /api/ops/deploy/status` 看 `startupCheck.results`，按 DOWN 项查对应中间件 |
| 启动即退出 | 查 `docker logs rag-prod-gateway`，多为 `fail-fast=true` + Flyway 版本不符/数据库不可达 |
| 停机卡住 30s | 看在途 SSE/请求数；必要时调小 `drain-timeout-seconds` |
| 容器 OOM | 看 `deploy.resources.limits` 与 `JAVA_OPTS`，prod 网关堆上限约 75%×2048m |
| Nacos 注册残留 | 确认 `deregister=true` 且进程走 `docker stop`；强杀会残留临时实例，等待心跳过期 |
| 端口冲突 | prod 只暴露 18180；gray/dev 调试端口与宿主基线冲突时改用 `-Env gray` 或调整 `.env` |

## 11. 门禁证据

本节为 P32 实测证据（2026-11-27，Windows 11 + Docker Desktop，Compose v2）。命令均在仓库根执行。

### 11.1 门禁① 三套编排隔离与资源限制

| 环境 | Compose 项目 | 服务数 | 资源限制 | 宿主端口 |
| --- | --- | --- | --- | --- |
| prod | `rag-agent-prod-env` | 12 | 12 | 仅 `rag-gateway:18180` |
| gray | `rag-agent-gray` | 12 | 12 | gateway 18190，agent 18181，kb 18182，中间件调试端口 |
| dev | `rag-agent-dev` | 12 | 12 | gateway 18180，agent 18181，kb 18182，中间件调试端口 |

- 三套 `docker compose -f deploy/compose/docker-compose.<env>.yml --env-file deploy/compose/.env.<env> config --quiet` 均 exit=0；
- prod 的 `services.*.ports` 只有 `rag-gateway`，MySQL/Redis/MinIO/Milvus/RabbitMQ/Seata/Nacos/Prometheus/Grafana 全部仅容器网络可达；
- 三套项目名与根基线 `rag-agent-prod` 均不重名（见 §3 警告）。

### 11.2 门禁② 启动自检与就绪语义

正常实例（profile dev，18180）：

```text
startupCheck passed durationMs=350
mysql 6ms (MySQL 8.0.46)        redis 309ms (PING=PONG)
milvus 6ms (collection=rag_chunks)  minio 16ms (bucket=rag-docs exists=true)
rabbitmq 1ms (127.0.0.1:25672 connected)  nacos 0ms (127.0.0.1:18848 connected)
flyway 3ms (version=18 pending=0)   config 0ms (required keys present)
readiness = UP
```

降级实例（18183，`RAG_DEPLOY_DEPENDENCY_RABBIT_PORT=19999`、`fail-fast=false`）：

- `/actuator/health/startup` = `DOWN`（status=failed），`/actuator/health/readiness` = `DOWN` 且 `down:["rabbitmq"]`，`readinessState` 仍为 UP；
- 进程保持运行；在 19999 起本地 TcpListener 后约 9s，readiness 自动回到 UP、`down:[]`（缓存 `cache-ttl-ms=5000`）。

fail-fast 实例（RabbitMQ 不可达 + `RAG_DEPLOY_STARTUP_CHECK_FAIL_FAST=true`）：进程 exit 1。
Flyway 不一致实例（`RAG_DEPLOY_STARTUP_CHECK_FLYWAY_EXPECTED_VERSION=99` + fail-fast）：exit 1，JSON 日志：

```text
[WARN] [deploy] 启动自检未通过 293ms: flyway=版本不一致 expected=99 actual=18
[ERROR] Application run failed @{className=java.lang.IllegalStateException; message=[deploy] Flyway 版本校验失败，拒绝启动: flyway=版本不一致 expected=99 actual=18}
```

### 11.3 门禁③ 优雅停机

SSE 端点：`GET /internal/agent/stream/chat?sessionId=51&query=...`（`X-Internal-Token` + `X-Auth-Token` + `X-Device-Fingerprint`）。

1. 开流后 `GET /api/ops/deploy/status`：`shutdown.activeSse=1`；
2. `POST /api/ops/deploy/drain` 返回 `state=DRAINING`、`activeSse=1`；
3. SSE 客户端收到 `event:completion`、`seq=2`、`data.finishReason=server_shutdown`、`message=服务端优雅停机，连接已关闭`；
4. DRAINING 期间新 `POST /api/chat` 返回 HTTP 503；
5. 汇总日志（`source=ops-api costMs=2368`）：

| 步骤 | 耗时 | 详情 |
| --- | --- | --- |
| stop-new-sse | 0ms | activeBefore=1 |
| drain-sse | 4ms | closed=1 |
| stop-mq-consumers | 1832ms | ok |
| stop-thread-pools | 511ms | ok |
| deregister-nacos | 21ms | ok |
| drain-inflight | 0ms | activeLeft=0 |

> 排查提示：SSE 会话来自 `agent_session` 表，不是 gateway 的 `sessions` 表；用错 id 会立即 `SESSION_NOT_FOUND` 并残留计数。

### 11.4 门禁④ JSON 日志与 MDC

profile `dev`（与 prod/gray 相同 JSON 编码）下 `logs/p32-json/gateway-service.json.log` 逐行 JSON，字段：`sequenceNumber/timestamp/level/threadName/loggerName/mdc/message/formattedMessage/arguments/throwable`。MDC 实测键：

```json
{"traceId":"6f085dd0ccbb454fac1b8330de639e6f","tenant_id":"tenant-default","model-provider":"ollama","route-status":"degraded","model-id":"sa-main","engine-mode":"spring-ai-alibaba"}
```

- `message` 保留 `{}` 占位符，格式化结果在 `formattedMessage`（Loki 查询用后者）；
- 轮转：`maxFileSize=100MB`、`maxHistory=10`、`totalSizeCap=2GB`（SizeAndTimeBasedRollingPolicy）；
- 中文在 Windows 控制台显示为 mojibake，文件本身为 UTF-8。

### 11.5 门禁⑤ 部署/备份/恢复/重置

在 prod 编排（项目 `rag-agent-prod-env`）上实测，未触碰根基线：

| 操作 | 结果 |
| --- | --- |
| `deploy.ps1 -Env prod -Action up -Services rag-mysql` | `rag-prod-mysql` healthy |
| `backup.ps1 -Env prod` | `backups/p32-prod-20261127-195520`：mysql.sql 35993B、mysql 卷 tgz 5835726B、compose/.env/prometheus/nacos 模板、manifest.json（12 镜像 + SHA-256） |
| `reset-env.ps1 -Env prod -Force` | 容器/网络/卷删除，`volExists=False` |
| `restore.ps1 -Env prod -BackupPath ... -Force -Services rag-mysql` | SHA-256 校验通过 → 卷恢复 → MySQL healthy → 导入成功；`p32_marker.note=backup-restore-ok` |
| `reset-env.ps1 -Env prod -KeepData -Force` | 容器删除、卷保留（True） |
| 篡改备份后 `restore -DryRun` | `校验失败: mysql.sql`，exit=1 |
| 最终 `reset -Force` | 卷清空 |

### 11.6 门禁⑥ 存量零回归

`mvn -B -o test`（backend）：**1206 tests / 0 failures / 0 errors**（common-core 76、ai-bridge 85、agent-toolkit 146、rag-service 189、rag-kb 377、agent-service 125、gateway-service 208），基线 1186 + P32 新增 20（启动自检 5、startup 探针 4、聚合健康 3、SSE 注册表 5、停机编排 3）。

### 11.7 门禁⑦ 双引擎 E2E 与全链路

gateway pid=12932（18180，profile dev，日志 `logs/p32-e2e`），进程全程未重启：

| 脚本 | 结果 |
| --- | --- |
| `e2e-agent-engine.ps1 -Engine spring-ai-alibaba -SkipDemo` | 10/10 PASS，会话 298，ENGINE `{engine:spring-ai-alibaba,fallback:false}` |
| `e2e-agent-engine.ps1 -Engine self-built -SkipDemo` | 10/10 PASS，会话 299，ENGINE `{engine:self-built,fallback:false}` |
| `e2e-demo.ps1` | 10/10 PASS（健康检查含 Ollama、上传 docId=157、RAG 请假流程、天气、审批 100、软删除语义） |

Nacos 原配置已恢复（`hadOriginal=True`），P25 根因字典 `rootCauses=7`。

### 11.8 回滚演练结论

- `rag.deploy.startup-check.enabled=false`：启动自检返回 `disabled`，readiness 仅由依赖健康决定（单元测试覆盖）；
- `rag.deploy.graceful-shutdown.enabled=false`：`POST /drain` 返回 409（`shutdown.enabled=false`），`@PreDestroy` 直接走 Spring 默认关闭流程（单元测试覆盖）；
- 开关按 `@ConfigurationProperties` 绑定，Nacos 刷新后会重新绑定；生产切换建议滚动重启，避免停机路径读到半更新状态。

## 12. 回滚清单

1. `rag.deploy.startup-check.enabled=false`：跳过启动自检（恢复 P31 启动行为）；
2. `rag.deploy.graceful-shutdown.enabled=false`：跳过排空（恢复 kill 即退）；
3. `deploy.ps1 -Env <env> -Action down`：回到根 `docker-compose.yml` + 手工 `java -jar` 基线；
4. `git revert <P32 commit>`；
5. 数据：`restore.ps1 -BackupPath <备份>`。
