# Docker 隔离拆分交付文档（网络 / 数据卷 / 端口）

> 任务口令：Docker隔离拆分：构建独立网络+独立数据卷，隔离姊妹项目端口与数据污染
> 执行分支：feature/distributed-agent（main 冻结，未做任何改动）
> 执行日期：2026-10-20　执行环境：Windows 11 + Docker Desktop（overlayfs，24 CPU / 7.6 GiB）
> 关联文档：docker-compose.yml（改造后）、docs/container-startup-plan.md、README.md §4.1、SESSION_STATE.md

---

## 1. 目标与验收口径

| 目标 | 验收口径 | 结果 |
|---|---|---|
| 网络隔离 | 6 个基础设施容器全部只挂 rag-agent-net（172.20.0.0/16），无容器挂默认 bridge，无新增全局网络 | 通过 |
| 数据卷规范化 | 全部命名卷（rag-{组件}-data），零匿名卷；seata 新增持久化卷 | 通过 |
| 端口隔离 | 业务端口迁到 18180/18181/18182，彻底避开姊妹项目独占的 18080 | 通过 |
| 容器编排补齐 | mysql/minio/milvus/seata 全部进 compose，统一 healthcheck + restart 策略 | 通过 |
| 数据不丢 | 重建前后 MySQL 逐表精确计数一致；MinIO/Milvus/MQ/Seata 数据可读 | 通过 |
| 功能不回归 | mvn clean package 160 测试全绿；e2e-demo.ps1 10/10 | 通过 |

## 2. 改造前基线（只读自检快照）

快照留存目录：logs/docker-isolation-backup-20261020-2040/（docker ps -a、docker inspect、卷/网络/端口/镜像清单、compose 备份、MySQL 全库 dump、各卷 tar.gz）

### 2.1 容器

| 容器 | 状态 | 端口映射 | 网络 | 数据卷 |
|---|---|---|---|---|
| rag-mysql | healthy | 13306→3306 | rag-agent-net | rag-mysql-data + init.sql 只读 bind |
| rag-redis | healthy | 16379→6379 | rag-agent-net | rag-redis-data |
| rag-minio | healthy | 19000→9000 / 19001→9001 | rag-agent-net | rag-minio-data(/minio_data) + 匿名卷(/data) |
| rag-milvus | healthy | 19531→19530 / 19092→9091 | rag-agent-net | rag-milvus-data |
| rag-rabbitmq | healthy | 15672→5672 / 25672→15672 | rag-agent-net | rag-rabbitmq-data |
| rag-seata | Exited(137)，2 天前退出 | 18091→8091 / 17091→7091（停止态） | **默认 bridge** | **无卷**（数据在容器内） |

Nacos / Sentinel 无容器实例：Nacos 为本地 standalone（18848/18849，未运行），Sentinel 为本地 jar，本次不部署容器。

### 2.2 改造前问题清单

1. 端口硬冲突：宿主机 18080 被姊妹项目 rag-dev-backend 占用（docker 代理进程 PID 37308），本项目 gateway 无法绑定。
2. 网络缺陷：rag-seata 挂默认 bridge，与项目网络不通，容器间只能绕宿主机端口通信。
3. 存储风险：rag-seata 无命名卷，容器重建即丢 sessionStore/root.data。
4. 匿名卷：rag-minio 镜像 Config.Volumes 声明 /data，Docker 自动创建匿名卷 dc6323ec54c3af3556ee3714c7cddb72a2624c7a46595bdcc2e694fdde7639b8（空），存在数据漂移风险。
5. 编排不全：mysql/minio/milvus/seata 未全部纳入 compose（seata 由 docker run 手工创建）。

### 2.3 姊妹项目占用（只读核对，未做任何关停）

| 项目 | 占用 |
|---|---|
| rag-dev-backend | 127.0.0.1:18080（硬冲突来源） |
| rag-dev-net | 172.23.0.0/16 |
| kb-redis / kb-milvus | 6379 / 19530+9091 |
| pgvector / 宿主 mysqld | 5432 / 3306 |

结论：本改造不动姊妹项目任何进程与容器，只通过改本项目端口/网络/卷实现永久规避。

## 3. 改造设计

### 3.1 网络层

- 复用既有独立 bridge 网络 rag-agent-net，子网维持 172.20.0.0/16，显式 name 避免 Compose 项目前缀歧义；
- 6 个基础设施容器（mysql/redis/minio/milvus/rabbitmq/seata）全部仅接入 rag-agent-net，禁止默认 bridge；
- 容器间通信一律走容器名（如 rag-minio:9000、rag-mysql:3306），不依赖宿主机端口；宿主机端口仅用于宿主侧 jar 进程联调；
- 未新增任何全局网络。

### 3.2 数据卷

| 卷名 | 挂载点 | 组件 | 说明 |
|---|---|---|---|
| rag-mysql-data | /var/lib/mysql | MySQL | 既有，未改动 |
| rag-redis-data | /data | Redis | 既有（AOF） |
| rag-minio-data | /minio_data | MinIO | 既有，真实对象数据 |
| rag-minio-cache-data | /data | MinIO | **新增**，占位消除镜像 /data 匿名卷（实际为空目录） |
| rag-milvus-data | /var/lib/milvus | Milvus | 既有（含嵌入式 etcd 数据） |
| rag-rabbitmq-data | /var/lib/rabbitmq | RabbitMQ | 既有 |
| rag-seata-data | /seata-server/sessionStore | Seata | **新增**，持久化 file 存储会话（root.data） |

改造后宿主机零匿名卷（已删除唯一遗留匿名卷，删除前已 docker cp 备份内容快照）。

### 3.3 端口规划（本项目专属段）

| 用途 | 改造前 | 改造后 | 说明 |
|---|---|---|---|
| Gateway（宿主 jar） | 18080（冲突） | **18180** | 与 rag-dev-backend 彻底错开 |
| Agent（宿主 jar） | 18081 | **18181** | 同段顺延，统一 181xx |
| RAG（宿主 jar） | 18082 | **18182** | 同上 |
| MySQL | 13306 | 13306 | 不变（kb/宿主 3306 已避让） |
| Redis | 16379 | 16379 | 不变（kb-redis 6379 已避让） |
| MinIO API/Console | 19000/19001 | 19000/19001 | 不变 |
| Milvus gRPC/健康 | 19531/19092 | 19531/19092 | 不变（kb-milvus 19530/9091 已避让） |
| RabbitMQ AMQP/UI | 15672/25672 | 15672/25672 | 不变 |
| Seata RPC/Console | 18091/17091 | 18091/17091 | 不变 |
| Nacos SDK/Console | 18848/18849 | 18848/18849 | 本地兜底，无容器 |

端口段约定：18180–18182 仅供本项目业务 jar；基础设施端口全部为高位非默认端口，与姊妹项目无交集。

### 3.4 Seata 收编进 compose（关键改动）

- 镜像：docker.1panel.live/seataio/seata-server:2.0.0（本机已缓存，pull_policy: missing）；
- 环境：SEATA_PORT=8091、SEATA_STORE_MODE=file、SEATA_REGISTRY_TYPE=file、SEATA_CONFIG_TYPE=file、SEATA_SERVICE_VGROUP_MAPPING=rag-tx-group=default、TZ=Asia/Shanghai；
- 卷：rag-seata-data → /seata-server/sessionStore（相对路径解析到 WorkDir=/seata-server）；
- 端口：18091→8091（RPC，客户端 grouplist 127.0.0.1:18091 不变）、17091→7091（Console）；
- 健康检查：curl -f http://127.0.0.1:7091/（15s 间隔 / 10 次 / 启动 30s）；
- restart: unless-stopped，网络 rag-agent-net。

## 4. 变更清单

### 4.1 容器编排

- docker-compose.yml：头部约束重写（网络/卷/端口段/容器名清单）；rag-minio 增加 rag-minio-cache-data:/data；新增 rag-seata 服务；volumes 增加 rag-minio-cache-data、rag-seata-data；
- 校验：docker compose config --quiet 通过，services 共 6 个。

### 4.2 后端端口配置

| 文件 | 行 | 改动 |
|---|---|---|
| backend/gateway-service/src/main/resources/application.yml | 6-7 / 260 / 300 | server.port 18180；注释同步；agent-base-url http://localhost:18181 |
| backend/agent-service/src/main/resources/application.yml | 2 / 6 / 120 | port 18181；注释同步（rag 18182） |
| backend/rag-service/src/main/resources/application.yml | 2 / 6 | port 18182；注释同步 |
| backend/gateway-service/src/main/java/com/rag/gateway/chat/SseProperties.java | 31-32 | 注释与默认值 http://localhost:18181 |
| backend/*/pom.xml | agent 3,78；gateway 3；rag 3,83 | 端口注释更新 |

### 4.3 脚本 / 工具 / 文档

- scripts/debug-upload.ps1、e2e-demo.ps1、mq-biz-ctxlost.ps1、mq-persist-hold.ps1、verify-p3-chat.ps1、verify-p3-recycle.ps1：base URL 18080→18180；
- postman/rag-agent.postman_collection.json：描述与 baseUrl → 18180；
- README.md：容器隔离说明、架构图 A2、4.1 标题、compose 说明、启动标志、访问 URL、端口表（新增 18180/18181/18182 与 RabbitMQ/Seata 端口行）；
- docs/api.md:7,376 → 18180；docs/container-startup-plan.md:167 追加端口迁移说明；docs/design-contract.md:33 追加「已被 docker-isolation 调整」留档注记；
- 历史里程碑文档（docs/distributed-*、prod-*、review-*、acceptance-summary.md）保留 18080 原文，作为历史记录不追改。

## 5. 执行步骤（含备份）

1. 备份（全部只读拷贝到 logs/docker-isolation-backup-20261020-2040/）：compose 原文件、docker ps -a、docker inspect、卷/网络/端口/镜像清单、MySQL 全库 dump（4.07 MB）、redis/minio/milvus/rabbitmq 卷 tar.gz、seata sessionStore 与容器内 /root 日志。
2. 修改 compose 与配置（见第 4 节），docker compose config 校验通过。
3. 停旧：docker cp 备份 seata sessionStore → docker rm -f rag-seata（原非 compose 管理） → docker compose stop（停 5 容器，不删卷）。
4. 起新：docker compose up -d → 自动创建 rag-minio-cache-data、rag-seata-data，重建 rag-minio，6 容器全部 healthy（seata 约 11s，milvus 约 17s）。
5. 改造后全量自检（见第 6 节）+ 数据核验（第 7 节）+ 构建与 E2E（第 8 节）。

## 6. 改造后自检报告

### 6.1 容器与网络归属

| 容器 | 状态 | 网络 | 容器 IP | 重启策略 | 端口 |
|---|---|---|---|---|---|
| rag-mysql | healthy | rag-agent-net | 172.20.0.2 | unless-stopped | 13306→3306 |
| rag-redis | healthy | rag-agent-net | 172.20.0.3 | unless-stopped | 16379→6379 |
| rag-minio | healthy | rag-agent-net | 172.20.0.4 | unless-stopped | 19000→9000 / 19001→9001 |
| rag-milvus | healthy | rag-agent-net | 172.20.0.5 | unless-stopped | 19531→19530 / 19092→9091 |
| rag-rabbitmq | healthy | rag-agent-net | 172.20.0.6 | unless-stopped | 15672→5672 / 25672→15672 |
| rag-seata | healthy | rag-agent-net | 172.20.0.7 | unless-stopped | 18091→8091 / 17091→7091 |

- 挂默认 bridge 的 rag-* 容器：0 个；
- 宿主网络子网：172.17 / 172.18 / 172.19 / 172.20 / 172.21 / 172.22 / 172.23，与 rag-agent-net（172.20.0.0/16）无重叠；
- 容器名固定、无随机后缀，脚本可直接寻址。

### 6.2 数据卷核验

- 6 个容器挂载全部为命名卷（mysql 另含 init.sql 只读 bind），匿名挂载 0 处；
- 宿主机 64 位 hex 匿名卷：0 个（原 dc6323ec…7639b8 已删除）；
- rag-* 命名卷 7 个：rag-mysql-data / rag-redis-data / rag-minio-data / rag-minio-cache-data / rag-milvus-data / rag-rabbitmq-data / rag-seata-data；与 rag-dev-*、kb-* 卷无交集。

### 6.3 端口占用核验

- 18180 / 18181 / 18182：改造后空闲（无监听），无姊妹项目占用；
- 18080：仍由姊妹项目 rag-dev-backend 占用（PID 37308，Docker Desktop 代理），本项目已不再使用该端口；
- 13306 / 16379 / 19000 / 19001 / 19531 / 19092 / 15672 / 25672 / 18091 / 17091：监听者均为本项目 6 个容器；
- 18848 / 18849（Nacos）：当前无监听（本地 Nacos 未运行，属既有本地兜底方案）。

### 6.4 重建验证

- Seata 持久化：向 /seata-server/sessionStore/8091/ 写入探针文件 → docker restart rag-seata → 文件仍在（同目录新生成 root.data），探针已删除，容器回到 healthy；
- MinIO：/minio_data 1.4 MB，含 rag-docs、a-bucket、.minio.sys 三个入口；/data（cache 卷）4 KB 空目录；
- Milvus：REST POST /v2/vectordb/collections/list 返回 rag_chunks；
- RabbitMQ：队列 rag.approval.queue / rag.approval.dlq 存在，消息数 0（idle 正常）。

## 7. 数据完整性核验（精确计数）

方法：改造前 dump（mysql-alldb.sql）导入临时库 rag_agent_verify，与线上库逐表 COUNT(*) 对比。

| 表 | 改造前备份 | 改造后线上 | 结论 |
|---|---|---|---|
| approvals | 58 | 58 | 一致 |
| bad_cases | 30 | 30 | 一致 |
| chat_messages | 450 | 450 | 一致 |
| doc_permission | 99 | 99 | 一致 |
| documents | 111 | 111 | 一致 |
| flyway_schema_history | 6 | 6 | 一致 |
| recycle_outbox | 57 | 57 | 一致 |
| sessions | 98 | 98 | 一致 |
| tool_records | 179 | 179 | 一致 |
| undo_log | 0 | 0 | 一致 |
| users | 2 | 2 | 一致 |

注：备份目录内 mysql-tables-fingerprint.txt 为 information_schema.table_rows 估算值（51/435/107/86/3…），不能作为精确基线；精确基线以上表为准。恢复 dump 时须先把 USE/语句中的库名 rag_agent 替换为 rag_agent_verify，否则会写回原库。

## 8. 构建与功能验证

1. 构建门禁：backend 下 mvn clean package → BUILD SUCCESS；测试 common 21 + rag 64 + agent 43 + gateway 32 = **160 全绿**，与基线一致零回归。
2. 端到端：以 gateway 单进程 local 模式启动（target/gateway-service-1.0.0.jar，绑定 18180），scripts/e2e-demo.ps1 → 健康检查、登录、会话、上传、知识库问答、天气问答、一次性文档上传、高危删除审批、批准执行、软删除语义 **10/10 PASS**。验证后进程已停止，宿主机 18180–18182 恢复空闲。
3. 依赖探活：/api/health 显示 mysql/redis/milvus/minio/ollama 全部 UP，证明 6 容器新端口映射对宿主侧 jar 完全可用。
4. 边界说明：agent/rag 独立进程（18181/18182）启动需 Nacos 18848 提供注册与配置，当前本地 Nacos 未运行，客户端重连 22 次后进程退出；这是既有本地兜底方案的运行前提，非本次改造引入。历史 P1/P4-1 已在该前提下实测 18181/18182 独立 health UP。

## 9. 回滚方案

1. 配置回滚：git revert 本次提交（或 checkout HEAD~1 -- docker-compose.yml 及配置/脚本/文档），端口与 compose 立即回到 18080 基线。
2. 容器回滚：docker compose down → 恢复 logs/docker-isolation-backup-20261020-2040/docker-compose.yml.bak 为 docker-compose.yml → docker compose up -d。命名卷未删除，数据不受影响。
3. 数据回滚：MySQL 用 mysql-alldb.sql 恢复；redis/minio/milvus/rabbitmq 用对应 tar.gz 恢复卷；seata sessionStore 用 seata-sessionStore.bak 恢复到 rag-seata-data。
4. Seata 单独回滚：其数据在独立卷 rag-seata-data 内，删除服务定义不影响其余 5 容器；删除卷前必须先 docker cp 备份。

## 10. 遗留与风险

- Seata 为单节点 file 存储，无集群/高可用；生产化需切 db 存储 + 集群（后续任务）。
- Nacos、Sentinel 仍为本地兜底（无容器），分布式注册/配置/持久化规则依赖本机进程；如需容器化另行下发任务。
- 基础设施端口仍为高位非默认端口（13306/16379/19000/19531/15672 等），属历史避让策略，本次不变。
- 镜像 tag 均为本机缓存版本（网络受限所致），网络恢复后的升级路径见 compose 内各服务注释与 docs/container-startup-plan.md。
- rag-minio-cache-data 为占位卷（空目录），仅为消除匿名卷；如后续 MinIO 版本不再声明 /data，可移除该挂载。

## 11. 常用运维命令速查

    # 启动/停止整套基础设施（不删卷）
    docker compose -f docker-compose.yml up -d
    docker compose -f docker-compose.yml stop

    # 自检：网络归属 / 卷 / 端口 / 健康
    docker ps --filter name=rag- --format 'table {{.Names}}\t{{.Status}}\t{{.Ports}}'
    docker network inspect rag-agent-net --format '{{range .Containers}}{{.Name}} {{.IPv4Address}}{{"\n"}}{{end}}'
    docker volume ls --filter name=rag-
    docker volume ls -q | Where-Object { $_ -match '^[0-9a-f]{64}$' }

    # 业务服务（需本机 Nacos 18848 或 gateway local 单进程模式）
    java -jar target/gateway-service-1.0.0.jar        # 18180
    java -jar target/agent-service-1.0.0-exec.jar    # 18181（注意 -exec 分类器）
    java -jar target/rag-service-1.0.0-exec.jar      # 18182（注意 -exec 分类器）

    # E2E
    scripts\e2e-demo.ps1
