# 容器启动计划（Container Startup Plan）

> 项目：企业私有知识库 Agent（RAG）
> 冻结依据：`docs/design-contract.md` v1.0（2026-10-14）§2
> 镜像方案：**离线启动版（全部使用本机已缓存官方稳定镜像）**，定稿于 2026-10-14 网络实测之后
> 编排文件：项目根目录 `docker-compose.yml` + `.env`

---

## 1. 最终镜像清单（缓存版 + 原因 + 升级指引）

| 服务 | 最终镜像:Tag | 本机状态 | 采用原因与升级指引 |
|---|---|---|---|
| rag-mysql | `mysql:8.0` | ✅ 已缓存（1.1GB） | 原计划 8.4.12 经镜像源 blob 下载超时不可达；回退本机缓存 8.0 稳定线。**升级指引**：网络恢复后改回 `mysql:8.4`（镜像源同步至 8.4.9），升级前先备份 rag-mysql-data 卷，再 `docker compose up -d --pull always` |
| rag-redis | `redis:7.4-alpine` | ✅ 已缓存（~58MB） | 原计划 8.8.2-alpine 拉取数分钟未完成（blob 超时）；回退本机缓存。**升级指引**：网络恢复后改回 `redis:8.8.2-alpine` 并 `--pull always` |
| rag-minio | `minio/minio:RELEASE.2025-04-22T22-12-26Z` | ✅ 已缓存（250MB） | 镜像源对该仓库不可达；本地缓存即用，`pull_policy: missing` 不联网校验。**升级指引**：网络恢复后可升至 `RELEASE.2025-09-07T16-13-09Z`（官方最新） |
| rag-milvus | `milvusdb/milvus:v2.5.4` | ✅ 已缓存（2.39GB） | 原计划 v2.5.27/镜像源 v2.5.9 主拉取链 50 分钟零结果；本机 kb-milvus(v2.5.4) 同款二进制已实证可运行。嵌入式 etcd 变量名以实测为准：`ETCD_USE_EMBED=true`（非 ETCD_USE_EMBEDDED）+ `ETCD_DATA_DIR=/var/lib/milvus/etcd` + `ETCD_CONFIG_PATH=/milvus/configs/advanced/etcd.yaml`。**升级指引**：网络恢复后可升 v2.5.9+（2.5.x 内滚动升级） |
| ~~rag-etcd~~ | （服务移除） | — | quay.io blob CDN（cdn01.quay.io）被阻断，镜像源亦未收录 etcd；改为 Milvus **嵌入式 etcd**（见 §4）。**升级指引**：网络恢复后可恢复独立 rag-etcd 服务 + `ETCD_ENDPOINTS` 并移除 `ETCD_USE_EMBEDDED` |
| ~~rag-attu~~ | （整块注释保留） | ❌ 未收录 | attuai/attu 镜像源 NAME_UNKNOWN、Hub 直连被拒。官方最新 v3.0.1（https://github.com/zilliztech/attu/releases/tag/v3.0.1 ）。**启用方式**：网络恢复后取消 compose 中注释块即可 |
| （一次性）mc | `minio/mc:RELEASE.2025-08-13T08-35-41Z` | ❌ 未缓存 | 若 mc 镜像同样拉不下来，**改用 MinIO Console 手动建桶**（见 §6） |

> **镜像版本追赶复测（2026-10-15，prod-p3 项10）——结论：仍受限，未升级**
> 本次复测四目标镜像的 metadata 与 blob 可拉取性，明细见 `docs/prod-p3-images.md`：
> - **目标 tag 核实**：mysql `8.4`（LTS 线）；redis 8.x-alpine 最新稳定补丁线 `8.8.3-alpine`（镜像源另有更新的 8.10.2-alpine，发布极近，保守取 8.8 线）；milvus `v2.5.27`（确为 v2.5.x 最新）；minio `RELEASE.2025-09-07T16-13-09Z`。
> - **metadata**：四个目标 manifest 经 `docker.1panel.live` 全部可达（mysql 20.2s / milvus 10.3s / minio 24.7s / redis latest 55s）；Docker Hub 直连仍 32s 超时。
> - **blob**：`docker pull redis:alpine`（~60MB，走 docker.1ms.run 与 docker.1panel.live 两路）实测 ~40 分钟零进展后人工终止——与 2026-10-14 一致，**blob 下载链仍受限**。
> - **处置**：不强行下载，四个服务 tag 维持本机缓存旧版；各镜像行注释已标注目标版本与「待网络恢复执行」步骤（含 mysql 卷备份、milvus 嵌入式 etcd 变量不变、unhealthy 即回滚纪律）。


> Milvus 配置改编自官方 standalone 模板（v2.5.x 分支）：
> https://github.com/milvus-io/milvus/blob/v2.5.4/deployments/docker/standalone/docker-compose.yml
> 本期差异：etcd 由独立服务改为嵌入式（`ETCD_USE_EMBED=true` + ETCD_DATA_DIR/ETCD_CONFIG_PATH），并按官方模板补齐
> MINIO_ADDRESS / MINIO_ACCESS_KEY_ID / MINIO_SECRET_ACCESS_KEY / MINIO_USE_SSL=false / MINIO_REGION。

---

## 2. 端口映射表（宿主机 → 容器）

| 服务 | 宿主机端口 | 容器端口 | 用途 |
|---|---|---|---|
| rag-mysql | 13306 | 3306 | MySQL |
| rag-redis | 16379 | 6379 | Redis（密码 ragredis2026） |
| rag-minio | 19000 | 9000 | S3 API |
| rag-minio | 19001 | 9001 | MinIO Console |
| ~~rag-etcd~~ | ~~12379~~ | ~~2379~~ | **预留未启用**（etcd 改嵌入式，本期不单独暴露） |
| **rag-milvus** | **19531** | 19530 | Milvus gRPC ⚠️ |
| **rag-milvus** | **19092** | 9091 | Milvus 管理/健康 ⚠️ |
| ~~rag-attu~~ | ~~13000~~ | ~~3000~~ | 本期不部署（注释保留，端口预留） |

⚠️ 关键规避：宿主机 **19530 / 9091** 已被既有容器 `kb-milvus` 占用，故本项目 Milvus 映射 **19531:19530** 与 **19092:9091**；宿主机 **6379** 被 `kb-redis` 占用，本项目 Redis 用 **16379**。

---

## 3. 网络与卷

- **Compose 项目名**：`rag-agent-prod`（顶层 `name:` 字段）
- **网络**：`rag-agent-net`（bridge，显式 name）
- **卷（显式 name，与 kb-* 完全隔离）**：
  - `rag-mysql-data` → /var/lib/mysql
  - `rag-redis-data` → /data
  - `rag-minio-data` → /minio_data
  - `rag-milvus-data` → /var/lib/milvus（含嵌入式 etcd 元数据）
  - ~~rag-etcd-data~~：随嵌入式 etcd 方案取消（网络恢复改回独立 etcd 时补回）
- **凭据**（`.env`，冻结）：MySQL root/`rag_root_2026`、库 `rag_agent`；Redis 密码 `ragredis2026`；MinIO `minioadmin/minioadmin`；Milvus 无认证。

---

## 4. 启动依赖顺序（depends_on + condition: service_healthy）

```
rag-mysql ──┐
rag-redis ──┤（无上游，各自独立健康检查）
rag-minio ──┴─→ rag-milvus（嵌入式 etcd，仅依赖 minio healthy）
```

1. `rag-mysql` / `rag-redis` / `rag-minio` 并行启动；
2. `rag-milvus` 等待 `rag-minio` healthy 后启动（start_period 120s；etcd 为进程内嵌，无独立服务）。
   嵌入式 etcd 由三个环境变量启用（v2.5.4 实测变量名）：
   `ETCD_USE_EMBED=true`、`ETCD_DATA_DIR=/var/lib/milvus/etcd`（随 rag-milvus-data 卷持久化）、
   `ETCD_CONFIG_PATH=/milvus/configs/advanced/etcd.yaml`（镜像内自带）。

---

## 5. 健康检查说明

| 服务 | 探测命令 | 周期 | 宽限 |
|---|---|---|---|
| rag-mysql | `mysqladmin ping -h localhost -p$MYSQL_ROOT_PASSWORD` | 10s/次×10 | start_period 40s |
| rag-redis | `redis-cli --no-auth-warning -a $REDIS_PASSWORD ping` | 10s/次×5 | — |
| rag-minio | `curl -f http://localhost:9000/minio/health/live` | 10s/次×5 | start_period 10s |
| rag-milvus | `curl -f http://localhost:9091/healthz` | 30s/次×5 | start_period 120s |

---

## 6. 首次启动命令（项目根目录 `D:\C_Userfiles\desktop\DSH\agent`，PowerShell）

```powershell
# 1) 语法校验（只读，已通过）
docker compose config

# 2) 拉起全部基础设施（全部镜像本机已缓存，pull_policy: missing，无需联网）
docker compose up -d

# 3) 观察状态直到全部 healthy
docker compose ps

# 4) MinIO 桶 rag-docs 初始化（二选一）
#    方式 A（mc 镜像可用时）：
docker run --rm --network rag-agent-net `
  -v "${PWD}/init/minio/init.sh:/init.sh:ro" `
  minio/mc:RELEASE.2025-08-13T08-35-41Z sh /init.sh
#    方式 B（mc 拉不下来时，离线兜底）：浏览器打开 http://localhost:19001
#    （minioadmin/minioadmin）→ Buckets → Create Bucket → 名称 rag-docs
```

启动后验证入口：
- MinIO Console：http://localhost:19001（minioadmin/minioadmin）
- MySQL：`mysql -h 127.0.0.1 -P 13306 -uroot -prag_root_2026 rag_agent`（应见 8 张表 + 用户 alice/bob）
- Redis：`docker exec -it rag-redis redis-cli -a ragredis2026 ping` → PONG
- Milvus：`curl http://localhost:19092/healthz`（后端经 gRPC 19531 连接）

---

## 7. 与既有 kb-* 容器无冲突说明（已只读核实）

`docker ps` 现状：`kb-milvus`(v2.5.4) 占宿主机 19530/9091；`kb-redis`(7.4-alpine) 绑 127.0.0.1:6379。
本项目端口（13306/16379/19000/19001/19531/19092）无一与其重叠；Milvus 用 19531:19530 / 19092:9091 错开。本项目网络 `rag-agent-net`、卷 `rag-*`、容器名 `rag-*` 与 kb-* 零重叠。注意：`rag-milvus` 与 `kb-milvus` 同为 v2.5.4，但二者是独立容器、独立嵌入式 etcd + 独立 rag-minio，数据互不连通。

---

## 8. 禁止命令清单（红线）

- ❌ `docker system prune` / `docker network prune` / `docker volume prune`
- ❌ 任何停止/删除/修改 kb-* 容器、镜像、卷、网络的操作
- ❌ 在本项目 compose 中部署 Ollama（LLM/Embedding 复用宿主机 `host.docker.internal:11434`）
- ❌ 修改宿主机已被占用的端口（19530 / 9091 / 6379）映射

---

## 9. 避坑提示（2026-10-14 网络实测全过程）

1. **Docker Hub 直连被拒**：`registry-1.docker.io` dial 直接 connection refused，无法直拉。
2. **镜像源 metadata 可达但 blob 下载极慢/超时**：redis 8.8.2-alpine（仅 ~60MB）拉取数分钟未完成；mysql:8.4 与 milvus v2.5.9 主拉取链 50 分钟零结果后终止——故本期全部回退本机缓存镜像（compose 统一 `pull_policy: missing`）。
3. **quay.io 元数据可达但 blob CDN（cdn01.quay.io）被阻断**：etcd 镜像无法获取，故取消独立 rag-etcd 服务，Milvus 改嵌入式 etcd。注意 v2.5.4 镜像的正确开关为 `ETCD_USE_EMBED=true`（早期文档/其他版本常见的 `ETCD_USE_EMBEDDED` 在本镜像不生效，曾导致崩溃循环），并须配套 `ETCD_DATA_DIR=/var/lib/milvus/etcd` 与 `ETCD_CONFIG_PATH=/milvus/configs/advanced/etcd.yaml`；依据为本机 kb-milvus(v2.5.4) 正常运行的实测环境变量。
4. **镜像源未收录 attuai/attu**（NAME_UNKNOWN）：Attu 本期不部署，compose 整块注释保留。
5. **网络恢复后的升级顺序**（参考）：① etcd 独立服务/嵌入式择一；② mysql 8.0→8.4、redis 7.4→8.8.2、milvus v2.5.4→v2.5.x、minio→RELEASE.2025-09-07；③ 取消 attu 注释。大版本升级前务必备份对应数据卷。
6. **init.sql 仅首启执行**：只在 rag-mysql-data 为空时跑一次；改表需手动执行或删卷重建（删卷高危，须确认）。
7. **Milvus 首次启动较慢**：start_period 120s 内探测失败重试属正常，观察 `docker logs rag-milvus` 至 `Proxy successfully started`。
8. **rag-docs 桶**：mc 脚本或 Console 手动二选一（§6），应用首次上传文档前确认桶存在。

---

## 10. rag-rabbitmq 端口规划（P4c，2026-10-16 已落地）

> 状态：**已部署 + 真实联调完成**。镜像本机已缓存（rabbitmq:3.13-management，运行版 3.13.7，
> RepoDigest `rabbitmq@sha256:e582c0bc7766f3342496d8485efb5a1df782b5ce3886ad017e2eaae442311f69`）；
> compose 已加 `rag-rabbitmq`，五容器全 healthy；mq 模式联调 a-f 通过（证据见 `docs/prod-p4c.md` §0.0）。
> 后端默认 `rag.approval.executor=async`（零 MQ 连接）；切 mq 用命令行/env 覆盖，回滚即切回 async。

### 10.1 命名空间（沿用本项目约定）
- 容器名 `rag-rabbitmq`；网络 `rag-agent-net`（复用）；数据卷 `rag-rabbitmq-data`（命名卷）；
- 镜像 `rabbitmq:3.13-management`；`restart: unless-stopped`；`pull_policy: missing`。
- 管理凭据：`RABBITMQ_DEFAULT_USER=ragmq` / `RABBITMQ_DEFAULT_PASS=ragmq2026`（写入 .env）。

### 10.2 宿主端口（落地时须重测，冲突则调整并同步 compose/README/prod-p4c）
- 实测（2026-10-16 `Get-NetTCPConnection -State Listen`）：本项目已占用
  18080/13306/16379/19000/19001/19531/19092；kb-* 占用 6379/9091/19530。
  > 2026-10-20 Docker 隔离拆分后：业务端口整体迁移为 18180/18181/18182（18080 让给姊妹项目
  > rag-dev-backend）；基础设施端口 13306/16379/19000+19001/19531+19092/15672+25672/18091+17091 不变。
  RabbitMQ 默认 5672/15672 及候选 15672/25672/15673/15682 **均空闲**。
- 建议映射（遵循「宿主=容器+10000」惯例）：
  - AMQP：宿主 **15672** → 容器 5672
  - Management UI：宿主 **25672** → 容器 15672（浏览器 http://localhost:25672，ragmq/ragmq2026）
- 备选（若 15672 被其他软件探测占用）：宿主 25672→5672、15682→15672，二者实测空闲。

### 10.3 依赖顺序与 healthcheck
- 后端 service `depends_on: rag-rabbitmq: condition: service_healthy`；
- healthcheck：`rabbitmq-diagnostics -q ping`，interval 15s/timeout 10s/retries 10/start_period 30s；
- 后端 `spring.rabbitmq.host=rag-rabbitmq`（容器内服务名）、`port=5672`；本地直跑后端时用 localhost:15672。

### 10.4 落地结果（已完成 2026-10-16）
- 镜像已本机缓存（无需联网 pull）；`docker compose up -d rag-rabbitmq` 启动即 healthy。
- 实际端口：宿主 15672→5672（AMQP）、25672→15672（Management http://localhost:25672，ragmq/ragmq2026），落地前复测均 FREE。
- DB schema 零变更；DLQ 本期仅日志留痕，不自动重放。
- 升级/回滚：升级改 tag 后 `docker compose up -d --pull always rag-rabbitmq`（先备份 rag-rabbitmq-data 卷）；
  回滚业务只需把 `rag.approval.executor` 切回 async（默认），MQ 容器可 `docker compose stop rag-rabbitmq` 而不影响 async 模式。
- 遗留建议：凭据 ragmq/ragmq2026 为演示口令，生产应走密钥管理并轮换；生产多实例建议改 quorum queue。
