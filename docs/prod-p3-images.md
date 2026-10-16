# prod-p3 项10：镜像版本追赶 —— 实测报告

> 任务来源：审查报告第三节 **项 10（镜像版本追赶）**
> 实测日期：2026-10-15（Asia/Urumqi, UTC+6）
> 范围：仅镜像 / docker-compose.yml / 文档；未触碰 backend 源码、e2e 脚本、api.md、postman。
> 运行项目：compose project `rag-agent-prod`；Docker 29.8.0。
> 结论一句话：**四个目标镜像 metadata 全部可达，blob 下载链仍受限（~40 分钟零进展），本次不执行升级，运行栈维持旧版并全部 healthy。**

---

## 1. 实测记录表

探测方法：先 `docker manifest inspect <镜像源>/<repo>:<tag>` 验证 metadata（tag 存在性 + 网络），metadata 可达后再 `docker pull` 实测 blob。Docker Hub 直连（registry-1.docker.io）本机不可达（32s 超时），metadata 与 blob 均走本机镜像源 `docker.1panel.live`（快）与 daemon 已配置的 `docker.1ms.run`。

| 服务 | 目标 tag | metadata 探测结果 | blob 实测 | 耗时 | 结论 |
|---|---|---|---|---|---|
| rag-mysql | `mysql:8.4`（8.4 LTS 线浮动 tag，指向最新 8.4.x） | ✅ 可达：`docker.1panel.live` 20.2s exit=0；`docker.1ms.run` 81s exit=0；Hub 直连 32s 超时 | 未单独拉取（1.1GB）；同链最小镜像 redis blob 已实测僵死，大镜像无成功可能 | metadata 合计 ~101s | 受限，维持 `mysql:8.0` |
| rag-redis | `redis:8.8.3-alpine`（8.8 线最新补丁；镜像源另收录更新的 `8.10.2-alpine`，发布极近，本次保守取审查报告原定 8.8 线） | ✅ 可达：tag 列表 API 列出 `8.0~8.10` 全部 alpine 补丁（8.8.3 / 8.10.2 均在）；`redis:latest` manifest 55.3s exit=0 | ❌ `docker pull redis:alpine` 两路镜像源（docker.1ms.run 32min+ / docker.1panel.live 18min+）零进展，人工终止 | blob 实测 ~40min（两路合计） | 受限，维持 `redis:7.4-alpine` |
| rag-milvus | `milvusdb/milvus:v2.5.27`（tag 列表确认即 v2.5.x 最新，v2.5.0~v2.5.27 全收录） | ✅ 可达：`docker.1panel.live` manifest 10.3s exit=0 | 未单独拉取（2.39GB）；blob 链同上受限 | metadata 10.3s | 受限，维持 `v2.5.4` |
| rag-minio | `minio/minio:RELEASE.2025-09-07T16-13-09Z`（2025-09 线最新，沿用 10-14 核实值） | ✅ 可达：`docker.1panel.live` manifest 24.7s exit=0（该仓库 tag 列表 API 返回空，故逐 tag manifest 探测） | 未单独拉取；blob 链同上受限 | metadata 24.7s | 受限，维持 `RELEASE.2025-04-22T22-12-26Z` |

失败原因定性：**镜像源 registry API / manifest 可达（metadata 正常），但层 blob 下载停滞**——最小镜像 redis（~60MB）在两路镜像源下均 ~40 分钟无任何完成输出，与 2026-10-14 实测现象一致（当时 mysql:8.4 / milvus v2.5.9 主拉取链 50 分钟零结果）。判定为出口网络对镜像源 blob CDN 的下载带宽/连接仍受限，非 tag 不存在、非认证失败。

---

## 2. 升级操作清单

**本次未执行任何升级**（blob 受限，按任务纪律不强行下载，不破坏现有运行栈）。

- compose 中四个 `image:` 行 tag **未改动**；仅在各服务注释块追加 2026-10-15 复测结论、目标版本与「待网络恢复执行」步骤（含回滚纪律）。
- `docker compose config --quiet` 校验 **exit=0**。
- 受控升级（网络恢复后）操作清单如下，届时逐条执行并回填：

| 顺序 | 服务 | 升级前 tag | 升级后 tag | 前置检查 | 健康验证 | 回滚 |
|---|---|---|---|---|---|---|
| 1 | rag-redis | `redis:7.4-alpine` | `redis:8.8.3-alpine` | 卷 rag-redis-data 保留 | `docker compose ps` healthy + 后端 redis=UP | 改回旧 tag `up -d rag-redis` |
| 2 | rag-minio | `RELEASE.2025-04-22T22-12-26Z` | `RELEASE.2025-09-07T16-13-09Z` | 卷 rag-minio-data 保留 | healthy + 后端 minio=UP | 同上 |
| 3 | rag-mysql | `mysql:8.0` | `mysql:8.4` | **先备份 rag-mysql-data 卷**（8.0→8.4 跨大版本，数据目录兼容风险） | healthy + 后端 mysql=UP | 启动失败/数据异常立即改回 `mysql:8.0` 并 `up -d rag-mysql`，记录错误日志 |
| 4 | rag-milvus | `milvusdb/milvus:v2.5.4` | `milvusdb/milvus:v2.5.27` | **嵌入式 etcd 环境变量不变**：`ETCD_USE_EMBED=true` / `ETCD_DATA_DIR=/var/lib/milvus/etcd` / `ETCD_CONFIG_PATH=/milvus/configs/advanced/etcd.yaml`；卷 rag-milvus-data 保留 | healthy（start_period 120s）+ 后端 milvus=UP | unhealthy 即改回 `v2.5.4` 并 `up -d rag-milvus` |

升级全部完成后验证：`http://localhost:18080/api/health` 五项（mysql/redis/milvus/minio/ollama）均 UP；若后端 jar 因依赖容器重启而退出，按 README 用 `java -jar target\rag-agent-backend-1.0.0.jar` 重启（日志 `logs\prod-p3-images.log` 为本任务命名，实际后端日志按 README/design-contract）。

---

## 3. 当前运行版本清单（2026-10-15 实测，升级前后无变化）

| 服务 | 运行镜像:Tag | 状态 | 端口映射（宿主机→容器） |
|---|---|---|---|
| rag-mysql | `mysql:8.0` | Up (healthy) | 13306→3306 |
| rag-redis | `redis:7.4-alpine` | Up (healthy) | 16379→6379 |
| rag-minio | `minio/minio:RELEASE.2025-04-22T22-12-26Z` | Up (healthy) | 19000→9000, 19001→9001 |
| rag-milvus | `milvusdb/milvus:v2.5.4` | Up (healthy) | 19531→19530, 19092→9091 |

- 后端健康端点 `http://localhost:18080/api/health`：`{"status":"UP", services:{mysql:UP, redis:UP, milvus:UP, minio:UP, ollama:UP}}`。
- 后端 Java 进程可访问（实测期间 PID 7032，由并行后端子代理重启过一次，健康端点五项 UP，与本任务无关）。
- 命名卷 `rag-mysql-data / rag-redis-data / rag-minio-data / rag-milvus-data` 全程未动，数据持久化无风险。
