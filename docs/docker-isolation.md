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

> 2026-10-20 增补：Nacos 已容器化（rag-nacos，接入 rag-agent-net + 命名卷 rag-nacos-data），详见 §12；Sentinel 仍为本地 jar（规则持久化在同一个 Nacos 中）。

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
- Nacos 容器化后为第 7 个（2026-10-20 增补，见 §12），同样仅接入 rag-agent-net；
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
| Nacos 主/Console | 18848/18849 | 18848/18849 | **容器 rag-nacos**（2026-10-20 增补，另含 SDK gRPC 19848 / cluster 19849 / raft 17848）；P6 起容器内部用官方默认 8848/8080/9848，宿主端口不变（映射见 §12.1） |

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
| rag-mysql | healthy | rag-agent-net | 172.20.0.8 | unless-stopped | 13306→3306 |
| rag-redis | healthy | rag-agent-net | 172.20.0.3 | unless-stopped | 16379→6379 |
| rag-minio | healthy | rag-agent-net | 172.20.0.5 | unless-stopped | 19000→9000 / 19001→9001 |
| rag-milvus | healthy | rag-agent-net | 172.20.0.4 | unless-stopped | 19531→19530 / 19092→9091 |
| rag-rabbitmq | healthy | rag-agent-net | 172.20.0.6 | unless-stopped | 15672→5672 / 25672→15672 |
| rag-seata | healthy | rag-agent-net | 172.20.0.7 | unless-stopped | 18091→8091 / 17091→7091 |
| rag-nacos | healthy | rag-agent-net | 172.20.0.2 | unless-stopped | 18848/18849/19848/19849/17848→同名 |

- 挂默认 bridge 的 rag-* 容器：0 个；
- **容器 IP 为动态分配**（compose 未固定 ipv4_address）：上表为 2026-10-21 实测快照，容器重建后可能变化（如重建 rag-nacos 后其取得 .2、mysql 顺延为 .8）。服务间调用一律用**容器名**（rag-mysql / rag-nacos …），不要硬编码 IP；需要固定时在各 service 下加 `networks.rag-agent-net.ipv4_address`。
- 宿主网络子网：172.17 / 172.18 / 172.19 / 172.20 / 172.21 / 172.22 / 172.23，与 rag-agent-net（172.20.0.0/16）无重叠；
- 容器名固定、无随机后缀，脚本可直接寻址。

### 6.2 数据卷核验

- 7 个容器挂载全部为命名卷（mysql 另含 init.sql 只读 bind），匿名挂载 0 处；
- 宿主机 64 位 hex 匿名卷：0 个（原 dc6323ec…7639b8 已删除）；
- rag-* 命名卷 8 个：rag-mysql-data / rag-redis-data / rag-minio-data / rag-minio-cache-data / rag-milvus-data / rag-rabbitmq-data / rag-seata-data / rag-nacos-data；与 rag-dev-*、kb-* 卷无交集。

### 6.3 端口占用核验

- 18180 / 18181 / 18182：改造后空闲（无监听），无姊妹项目占用；
- 18080：仍由姊妹项目 rag-dev-backend 占用（PID 37308，Docker Desktop 代理），本项目已不再使用该端口；
- 13306 / 16379 / 19000 / 19001 / 19531 / 19092 / 15672 / 25672 / 18091 / 17091：监听者均为本项目 6 个容器；
- 17848 / 18848 / 18849 / 19848 / 19849（Nacos）：容器化后由 rag-nacos 监听（2026-10-20 增补）；宿主侧业务 jar 仍用 127.0.0.1:18848，容器间用 rag-nacos:18848。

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
- Nacos 已于 2026-10-20 容器化（rag-nacos + rag-nacos-data，见 §12）；Sentinel 仍为本地 jar（规则持久化在 Nacos 内，不依赖本地文件）。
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

    # Nacos 容器（2026-10-20 增补）
    docker compose up -d rag-nacos
    docker logs -f rag-nacos
    docker compose stop rag-nacos && docker compose up -d rag-nacos   # 重建：配置/账号随卷保留

    # 业务服务（需 Nacos 18848 可达：容器 rag-nacos / 本地兜底 / gateway local 单进程模式）
    java -jar target/gateway-service-1.0.0.jar        # 18180
    java -jar target/agent-service-1.0.0-exec.jar    # 18181（注意 -exec 分类器）
    java -jar target/rag-service-1.0.0-exec.jar      # 18182（注意 -exec 分类器）

    # E2E
    scripts\e2e-demo.ps1

---

## 12. Nacos 容器化部署（2026-10-20 首版 / 2026-10-21 P6 修订）

任务口令：《Nacos容器化部署：接入rag-agent-net、持久化卷、替代本地D:\Nacos兜底》。目标：把 P2 阶段的「本地 D:\Nacos standalone 兜底」升级为本项目私有容器，端口 / 配置 dataId / 客户端参数全部保持不变，业务侧零改动。

> P6 修订要点：容器内部端口改为 Nacos 官方默认（8848 main / 8080 console / 9848 gRPC / 9849 cluster / 7848 raft），宿主端口维持 18848/18849/19848/19849/17848 不变；新增 `nacos.docker-mode` 双模式开关；完整指南见 [docs/nacos-container-guide.md](nacos-container-guide.md)。

### 12.1 编排定义（docker-compose.yml → services.rag-nacos）

| 项 | 取值 | 说明 |
|---|---|---|
| 镜像 | docker.1panel.live/nacos/nacos-server:v3.0.2 | 与本地兜底同版本（docs/distributed-p2.md 记录 3.0.2）；pull_policy: missing |
| 容器名 / 网络 | rag-nacos / rag-agent-net | 仅挂项目私有网络，容器间 rag-nacos:8848 直连（内网端口 = 容器内部端口），不绕宿主端口 |
| 端口（容器内） | 8848 主 / 8080 Console / 9848 SDK gRPC / 9849 cluster / 7848 raft | Nacos 官方默认；SDK gRPC = 主端口 +1000，客户端自动推导 |
| 端口（宿主映射） | 18848→8848 / 18849→8080 / 19848→9848 / 19849→9849 / 17848→7848 | 宿主侧视角与历史完全一致（18848/18849/19848），存量脚本零改动 |
| 数据卷 | rag-nacos-data → /home/nacos/data | 内嵌 Derby（配置、注册快照、控制台账号）随卷持久化 |
| 重启策略 | unless-stopped | 宿主重启后自动拉起 |
| 健康检查 | curl http://127.0.0.1:8080/（控制台根） | start_period 60s，interval 15s，retries 20；控制台就绪即 main 就绪，且不依赖鉴权 |
| 资源 | JVM_XMS/XMX 512m，XMN 256m | 宿主 Docker VM 仅 7.62GiB，留给其余 6 容器与三服务 |
| MODE | standalone | 单机；无集群依赖 |

### 12.2 环境变量（.env，不入库）

    NACOS_AUTH_TOKEN=<Base64，≥32 字节原文>     # 镜像 docker-startup.sh 强制校验
    NACOS_AUTH_IDENTITY_KEY=serverIdentity      # 与 docs/distributed-p5b-sentinel.md:16-21 既有约定对齐
    NACOS_AUTH_IDENTITY_VALUE=local-dev-2026
    NACOS_AUTH_ENABLE=false                     # 服务端鉴权关闭，与既有匿名客户端一致

> 坑位记录：.env 中不要出现反引号（Compose 解析报 line 19: unexpected character）；NACOS_AUTH_IDENTITY_KEY 必须与客户端 header 一致，否则配置读写 403。

### 12.3 配置与规则（与本地兜底同名同组，零迁移成本）

| dataId | group | 内容要点 |
|---|---|---|
| rag-gateway.yaml | DEFAULT_GROUP | rag.meta.config-source: rag-nacos-container、published-at: 2026-10-20 |
| rag-agent.yaml | DEFAULT_GROUP | agent 服务同名配置 |
| rag-rag.yaml | DEFAULT_GROUP | rag 服务同名配置 |
| rag-gateway-flow-rules.json | SENTINEL_GROUP | /api/auth/login count=2；/api/chat/stream count=1 |
| rag-gateway-degrade-rules.json | SENTINEL_GROUP | []（空数组，占位以便动态下发） |

发布方式（Nacos 3.x admin API，header 用 serverIdentity: local-dev-2026）：

    POST http://127.0.0.1:18848/nacos/v3/admin/cs/config
    body: dataId / groupName / namespaceId=public / type=json|yaml / content

> 坑位记录：配置内容必须纯 ASCII（或显式 UTF-8 且无中文标点），否则服务端 YAML 解析报 `org.yaml.snakeyaml.error.YAMLException: java.nio.charset.MalformedInputException: Input length = 1`。

控制台首次初始化 admin（Nacos 3.x 无默认账号）：

    POST http://127.0.0.1:18849/v3/auth/user/admin   body: password=nacos

### 12.4 双模式开关 nacos.docker-mode（P6 引入）

`spring.config.import: optional:nacos:xxx.yaml` 在 config-data 阶段解析，早于 application.yml 装配，
因此地址切换由 `EnvironmentPostProcessor` 完成（不能只靠 yml 占位符）：

    backend/common-core/src/main/java/com/rag/common/config/NacosModeEnvironmentPostProcessor.java
      implements EnvironmentPostProcessor, Ordered；order = HIGHEST_PRECEDENCE + 5（早于 ConfigDataEnvironmentPostProcessor +10）
      写入 spring.cloud.nacos.server-addr / sentinel.nacos.server-addr / nacos.active.addr，置于属性源首位

| 模式 | 触发 | 目标地址 | 用途 |
|---|---|---|---|
| docker（默认） | 不设变量 或 `NACOS_DOCKER_MODE=true` | 127.0.0.1:18848 | 项目容器 rag-nacos（宿主调试视角） |
| external | `NACOS_DOCKER_MODE=false` | 127.0.0.1:8848（`NACOS_EXTERNAL_ADDR` 可覆盖） | 外部独立 Nacos（公司测试/生产配置中心） |

优先级：`NACOS_SERVER_ADDR`（显式覆盖，兼容旧用法） > 模式地址 > 默认值。
辅助脚本：`scripts/nacos-mode.ps1`（`-Mode docker|external|status`，点号加载留变量）。
验证点：启动日志 `[NacosMode] docker-mode=... server-addr=...`。

| 其他部署形态 | Nacos 地址 | 方式 |
|---|---|---|
| 服务自身容器化后 | rag-nacos:8848 | `NACOS_SERVER_ADDR=rag-nacos:8848`（内网服务名 + 容器内部端口） |
| Nacos 整体宕机 | 本地 application.yml | `optional:nacos:` 缺失即降级，不阻塞启动 |
| 本地 D:\Nacos 兜底 | 127.0.0.1:18848 | 与 docker 模式地址一致，容器停、本地 Nacos 起时无需改配置 |

改动清单：新增 `NacosModeEnvironmentPostProcessor` + `META-INF/spring.factories` 注册；
gateway/agent/rag 三个 application.yml 的 server-addr 保留可覆盖变量并在同段声明 `nacos.docker-mode`；
gateway 的 `sentinel.nacos.server-addr` 与配置中心同源；SentinelGatewayFilter 默认值兼容。
本地 D:\Nacos 兜底路径保留未删。

### 12.5 验证记录（全部实测）

1. 容器：rag-nacos healthy，容器 IP 172.20.0.2（动态），宿主端口 18848/18849/19848/19849/17848 全部映射到 8848/8080/9848/9849/7848；docker inspect 显示卷只挂 rag-nacos-data，零匿名卷。P6 复核：`docker ps` 映射为 `18848->8848, 18849->8080, 19848->9848`，容器内 `du -sh /home/nacos/data` = 729.8M。
2. 控制台：http://127.0.0.1:18849/ 返回 200，admin 初始化为 nacos/nacos，POST /v3/auth/user/login 返回 accessToken。
3. 配置读取：gateway 日志 [Nacos Config] Load config[dataId=rag-gateway.yaml, group=DEFAULT_GROUP] success；订阅 rag-gateway-flow-rules.json / rag-gateway-degrade-rules.json（SENTINEL_GROUP）add-listener ok；日志 [Sentinel] Nacos 规则数据源就绪 server=127.0.0.1:18848。
4. 注册发现：gateway/agent/rag 三进程同时运行，GET /nacos/v1/ns/service/list 返回 rag-gateway / rag-agent / rag-rag 三个服务，实例 healthy=true（192.168.59.1:18180/18181/18182）。
5. 规则动态生效（无需重启）：把 /api/auth/login 的 count 从 2 改为 100，等 5s 后连发 6 次登录 → 全部放行（code=1001 为凭据错误，非限流）；改回 2 后 → 1 次 1001 + 5 次 code=4299。Sentinel block 日志 C:\Users\night\logs\csp\sentinel-block.log 记录 21:19:58|1|/api/auth/login,FlowException,default,gateway,|5,0。
   - 注意：被限流时 HTTP 状态仍是 200，必须看响应体 code=4299，不能只看状态码。
6. 持久化（门禁⑤）：docker stop rag-nacos && docker rm rag-nacos && docker compose up -d rag-nacos → 28s healthy；5 个 dataId 全部 GET /nacos/v1/cs/configs HTTP 200（内容长度 252/250/248/219/2 字节）；卷内文件数 214 → 229（重建后控制台会话/快照新增），配置与账号均未丢失。注册信息属临时态，服务重启后重新注册（实测三服务可同时注册）。
7. 回归：backend 下 mvn package → 160 测试全绿（common 21 + rag 64 + agent 43 + gateway 32）；scripts/e2e-demo.ps1（gateway local 模式，base 18180）→ 10/10 PASS。

P6 复核（2026-10-21，容器内部端口 8848 + 双模式）：

9. 端口映射：`docker ps` = `18848->8848, 18849->8080, 19848->9848, 19849->9849, 17848->7848`；`/v3/console/server/state` 返回 `server_port=8848`、`version=3.0.2`、`startup_mode=standalone`。
10. 持久化：`docker compose up -d --force-recreate rag-nacos` 重建 + `docker restart` 后，配置仍 5 条（rag-gateway.yaml / rag-agent.yaml / rag-rag.yaml / rag-gateway-flow-rules.json / rag-gateway-degrade-rules.json），admin `nacos/nacos` 登录成功（tokenTtl 18000），卷 `/home/nacos/data` = 729.8M。备份：`logs/p6-backup/rag-nacos-data-*.tar.gz`。
11. 双模式（门禁④）：同一 gateway jar 分别启动——
    - `docker-mode=true`：日志 `[NacosMode] docker-mode=true (项目容器 rag-nacos) server-addr=127.0.0.1:18848`，项目 Nacos 服务列表出现 `rag-gateway`（healthyInstanceCount=1），`/api/health` 返回 200；
    - `docker-mode=false`：临时外部 Nacos（8848）上日志 `[NacosMode] docker-mode=false server-addr=127.0.0.1:8848`，外部 Nacos 服务列表出现 `rag-gateway`，项目 Nacos 未新增；验证后临时容器已删除。
12. 三服务同注册（门禁②）：gateway(18180) + agent(18181) + rag(18182) 三进程同时以 `NACOS_DOCKER_MODE=true` 启动（`-Xmx256~288m` 紧凑参数），Nacos 服务列表同时出现 `rag-gateway`(192.168.59.1:18180) / `rag-rag` / `rag-agent`，各 healthyInstanceCount=1；三者日志均 `[Config-fixed-public-127.0.0.1_18848] [subscribe] ... [add-listener] ok`，即各自从项目容器 Nacos 读取配置成功。
12.1 Sentinel 动态规则（门禁③）：v3 admin 发布 rag-gateway-flow-rules.json，count 2→100 后 8s 内 6 次 `/api/auth/login` 全部 code=1007（通过限流）；改回 count=2 后恢复为 1007,4299,4299,4299,4299,4299（限流时 HTTP 200，须看响应体 code=4299）；配置内容已复原。
12.2 Sentinel / 配置（门禁⑤）：docker 模式启动日志 `[Nacos Config] Load config[dataId=rag-gateway.yaml] success`、两条 `SENTINEL_GROUP` 规则 `add-listener ok`、`[Sentinel] Nacos 规则数据源就绪 server=127.0.0.1:18848`。
13. 单测（门禁⑥）：`mvn -B test` → 168 全绿（基线 160 + 新增 NacosModeEnvironmentPostProcessorTest 8），零回归。
14. E2E（门禁⑦）：**10/10 PASS**。启动宿主 Ollama（`ollama serve`，OLLAMA_MODELS=D:\Ollama\models，bge-m3 1024 维）后，以 **docker 模式**启动 gateway（`-Xmx320m -Xss256k -XX:MaxMetaspaceSize=192m -XX:ActiveProcessorCount=2 -XX:+UseSerialGC -XX:TieredStopAtLevel=1`，日志 `[NacosMode] docker-mode=true ... 127.0.0.1:18848`，21.7s 启动），`/api/health` 五项全 UP（mysql/redis/milvus/minio/ollama），`scripts/e2e-demo.ps1` 结果 PASS=10 FAIL=0（会话 104、上传 docId=130 chunk 2、问答命中请假流程、天气、一次性文档 131、高危删除审批 62 → APPROVED/SUCCEEDED、/docs 无 + /recycle 有），EXITCODE=0。
    > 首次执行时宿主 Ollama 未运行（11434 拒绝连接），E2E 为 PASS=3 FAIL=6、失败项全部是「Embedding 服务不可用」——属宿主模型服务前置缺失，非改造回归；Ollama 恢复后同一 jar 立即 10/10。
8. 重建后 jar 复核：用本次重新打包的 gateway-service-1.0.0.jar 单进程起 18180（命令见 12.6「内存紧张时的启动参数」）→ E2E 10/10 PASS（RAG 问答 subAgent、天气、上传、高危删除审批 61、软删除 /docs 无 + /recycle 有），证明 yml 改动已进入产物且无功能回归。

### 12.6 运维命令

    # 启停 / 重建（不删卷）
    docker compose up -d rag-nacos
    docker compose stop rag-nacos
    docker compose up -d --force-recreate rag-nacos

    # 日志 / 健康
    docker logs -f rag-nacos
    docker inspect rag-nacos --format '{{.State.Health.Status}} {{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}'

    # 健康（控制台端口，Root 上下文）
    curl -s "http://127.0.0.1:18849/v3/console/server/state"

    # 取 token（Nacos 3.x 控制台登录；首次需先 POST /v3/auth/user/admin）
    curl -s -X POST "http://127.0.0.1:18849/v3/auth/user/login" -d "username=nacos&password=nacos"

    # 配置读取 / 发布（v3 admin，走主端口 18848 的 /nacos 上下文；v1 接口在 3.0 已移除）
    curl -s "http://127.0.0.1:18848/nacos/v3/admin/cs/config/list?pageNo=1&pageSize=20&namespaceId=public&accessToken=<token>"
    curl -s -X POST "http://127.0.0.1:18848/nacos/v3/admin/cs/config" -H "accessToken: <token>" -d "dataId=rag-gateway-flow-rules.json&groupName=SENTINEL_GROUP&namespaceId=public&type=json&content=[]"

    # 卷备份 / 恢复
    docker run --rm -v rag-nacos-data:/d -v ${PWD}\logs:/b alpine tar czf /b/rag-nacos-data.tar.gz -C /d .
    docker run --rm -v rag-nacos-data:/d -v ${PWD}\logs:/b alpine sh -c "rm -rf /d/* && tar xzf /b/rag-nacos-data.tar.gz -C /d"

    # 查看已注册服务（v3 admin）
    curl -s "http://127.0.0.1:18848/nacos/v3/admin/ns/service/list?pageNo=1&pageSize=20&namespaceId=public&accessToken=<token>"

    # 双模式开关（当前会话）
    . .\scripts\nacos-mode.ps1 -Mode docker
    . .\scripts\nacos-mode.ps1 -Mode external -Addr 127.0.0.1:8848
    .\scripts\nacos-mode.ps1 -Mode status

    # 内存紧张时的启动参数（宿主 IDE + Ollama 常驻，FreeGB 常 < 2.5）
    # 症状：-Xmx768m 起不来或运行中静默消失，日志仅 [warning][os,thread] Failed to start thread ... _beginthreadex failed (EACCES)
    java -Xmx320m -Xss256k -XX:MaxMetaspaceSize=192m -XX:ActiveProcessorCount=2 \
         -XX:+UseSerialGC -XX:TieredStopAtLevel=1 \
         -XX:+HeapDumpOnOutOfMemoryError -Xlog:gc:file=logs\gw.gc.log \
         -jar backend\gateway-service\target\gateway-service-1.0.0.jar

### 12.7 回滚

1. 代码/编排回滚：git revert <nacos commit>，或 git checkout HEAD~1 -- docker-compose.yml backend/*/src/main/resources/application.yml；
2. 容器回滚：docker compose stop rag-nacos（卷 rag-nacos-data 保留，不删除）；
3. 兜底运行：恢复本地 D:\Nacos\nacos standalone（18848/18849），业务侧无需改动（默认地址即 127.0.0.1:18848）；或直接用 gateway local 单进程模式跑 E2E；
4. 数据回滚：用 12.6 的卷备份 tar.gz 覆盖 rag-nacos-data 后重启容器。

### 12.8 遗留风险

- Nacos 单机 standalone + 内嵌 Derby：不支持集群/高可用，配置量大时性能受限，生产化需外置 MySQL + 集群（后续任务）。
- **gRPC 端口是推导出来的**：Nacos 客户端按 `server-addr 主端口 + 1000` 连接 SDK gRPC。宿主映射 18848→8848 时必须同时映射 19848→9848，否则客户端报 `Server check fail ... port 9848 is available` 并反复重连。接入**外部 Nacos** 时同理：外部服务若只暴露 8848 而没暴露 9848，客户端仍会失败（实测临时外部实例补齐 9848 映射后立即注册成功）。这是 P6 排障最容易踩的坑。
- **宿主内存**：本机 15.74GiB，Docker VM 7.6GiB，同时运行 7 个 rag-* 容器 + 姊妹项目容器（rag-dev-* / kb-* / pgvector）时 `FreePhysicalMemory` 在 0～1.5GiB 间波动。内存紧张时宿主侧 jar 会静默退出（无 ERROR、无 hs_err），必须用 §12.6 的紧凑 JVM 参数。
- **Ollama 不随开机自启**：E2E 依赖它做 Embedding（bge-m3，1024 维）。未启动时 11434 拒绝连接，E2E 会以「Embedding 服务不可用」失败 6 项。跑 E2E 前先 `ollama serve`（`OLLAMA_MODELS=D:\Ollama\models`），并确认 `curl http://127.0.0.1:11434/api/tags` 返回 bge-m3。
- 容器堆固定 512m：受宿主 Docker VM 7.62GiB 限制，与 IDE 同时运行时会挤压（实测三服务 + 7 容器同时跑需 ~3.5GB 空闲）。宿主 jar 三服务在 FreeGB < 2.5 时易触发线程创建失败（_beginthreadex EACCES）静默退出，请用 12.6「内存紧张时的启动参数」启动，或先停非必需容器（如 rag-seata）腾内存。
- 注册实例依赖服务存活：服务停止后实例在 ~15s 心跳超时后摘除，属 Nacos 临时实例语义，不是持久化缺陷。
- Sentinel 仍为本地 jar（非容器），其规则数据源指向同一 rag-nacos；容器化另立任务。

## 13. Milvus 容器标准化 + 向量库双模式（P7，2026-10-22）

> 分支：feature/distributed-agent（main 未动，仍 b65c475）
> 目标：rag-milvus 编排标准化（命名卷、健康检查、重启策略、资源限额）+ `milvus.docker-mode` 双模式（项目容器 / 原本地实例）+ Nacos 动态下发向量库连接参数；RAG 检索/分块/召回/重排业务代码零改动。

### 13.1 目标与结论

| # | 目标 | 实现 | 实测结论 |
|---|------|------|----------|
| 1 | 持久化脱离宿主裸目录 | 命名卷 `rag-milvus-data` → `/var/lib/milvus`（数据 + 嵌入式 etcd 同卷） | 删容器重建后 rowCount=117 / count(*)=112 前后一致，卷 300.4M ✅ |
| 2 | 零匿名卷 | 仅命名卷挂载 | 项目容器匿名卷 0（见 13.5 ⑥） ✅ |
| 3 | 健康检查 / 重启 / 限额 | `curl -f http://localhost:9091/healthz`（30s，start_period 120s）、`restart: unless-stopped`、limits 2GiB / 4 CPU、reservations 512MiB | `docker inspect` → healthy、mem=2147483648、nanoCpus=4000000000 ✅ |
| 4 | 双模式开关 | `milvus.docker-mode=true/false`（+ `MILVUS_DOCKER_MODE`） | true/false 两模式均启动、连通、E2E 10/10 ✅ |
| 5 | Nacos 动态下发 | rag.milvus.uri/database/shards-num 下发即生效，`@RefreshScope` 重建 MilvusClientV2 | 发布→58s 内重建为新地址，回滚配置即复原，全程不重启 ✅ |
| 6 | 存量向量兼容 | 两种模式共用同一集合 `rag_chunks`，不做迁移/重灌 | 切模式检索结果一致，无重新向量化 ✅ |
| 7 | 业务代码零改动 | 仅配置适配层（后置处理器 + @RefreshScope + 2 行 collection 参数） | 检索/分块/召回/重排类未改 ✅ |
| 8 | 运维脚本 | `scripts/milvus-mode.ps1`（docker/local/publish/status） | status/publish 实测可用 ✅ |

### 13.2 rag-milvus 编排（改造后）

```yaml
  rag-milvus:
    image: milvusdb/milvus:v2.5.4
    container_name: rag-milvus
    restart: unless-stopped
    pull_policy: missing
    command: ["milvus", "run", "standalone"]
    security_opt:
      - seccomp:unconfined
    environment:
      ETCD_USE_EMBED: "true"          # v2.5.4 镜像正确变量名（非 ETCD_USE_EMBEDDED）
      ETCD_DATA_DIR: /var/lib/milvus/etcd
      ETCD_CONFIG_PATH: /milvus/configs/advanced/etcd.yaml
      MINIO_ADDRESS: rag-minio:9000
      MINIO_ACCESS_KEY_ID: ${MINIO_ROOT_USER}
      MINIO_SECRET_ACCESS_KEY: ${MINIO_ROOT_PASSWORD}
      MINIO_USE_SSL: "false"
      MINIO_REGION: us-east-1
    ports:
      - "19531:19530"   # gRPC（宿主 19530 被姊妹项目 kb-milvus 占用）
      - "19092:9091"    # metrics/healthz（宿主 9091 同上）
    volumes:
      - rag-milvus-data:/var/lib/milvus
    healthcheck:
      test: ["CMD", "curl", "-f", "http://localhost:9091/healthz"]
      interval: 30s
      timeout: 20s
      retries: 5
      start_period: 120s
    deploy:
      resources:
        limits:
          cpus: "4.0"
          memory: 2g
        reservations:
          memory: 512m
    depends_on:
      rag-minio:
        condition: service_healthy
    networks:
      - rag-agent-net
```

要点：
- 元数据不依赖独立 etcd 容器（`ETCD_USE_EMBED=true`），etcd 数据随 `/var/lib/milvus` 同卷持久化，重建容器元数据不丢。
- 对象存储用项目内 `rag-minio`，与姊妹项目 kb-milvus（本地存储）互不干扰。
- 限额对 compose v2 生效口径为 `deploy.resources`；实测 `docker inspect` 已落到 HostConfig（Memory/NanoCpus），非仅编排声明。
- 端口保持 19531/19092 不变（P6 基线），不新增宿主端口占用。

### 13.3 双模式开关 `milvus.docker-mode`

| 模式 | 开关值 | 默认地址 | 适用场景 |
|------|--------|----------|----------|
| docker | `true`（默认） | 宿主进程 `http://127.0.0.1:19531`；容器内进程 `http://rag-milvus:19530`（application-docker.yml 显式值） | 项目内 rag-milvus 容器，日常开发/联调 |
| local | `false` | `http://127.0.0.1:19530`（原本地 Milvus 实例），可用 `MILVUS_EXTERNAL_URI` 覆盖 | 复用 D 盘本地 Milvus 部署，或指向任意外部实例 |

实现：`backend/common-core/src/main/java/com/rag/common/config/MilvusModeEnvironmentPostProcessor.java`
- `EnvironmentPostProcessor` + `Ordered`，`order = HIGHEST_PRECEDENCE + 20`（**晚于** `ConfigDataEnvironmentPostProcessor`=+10），因此在 config-data（Nacos / application.yml）解析之后才执行，兜底值以 `addLast`（最低优先级）注入。
- 环境变量：`MILVUS_DOCKER_MODE`、`MILVUS_DOCKER_URI`、`MILVUS_EXTERNAL_URI`、`MILVUS_URI`；系统属性同名。
- 启动打印（UTF-8 控制台）：
  - `[MilvusMode] docker-mode=true (项目容器 rag-milvus, 宿主映射 19531) uri=http://127.0.0.1:19531`
  - `[MilvusMode] docker-mode=false (原本地 Milvus 实例) uri=http://127.0.0.1:19530`

**地址解析优先级（已单测锁定）**：

```
MILVUS_URI（强制覆盖，addFirst）
  > Nacos rag-rag.yaml / rag-gateway.yaml 的 rag.milvus.uri
  > application.yml / application-docker.yml 的 rag.milvus.uri
  > milvus.docker-mode 推导的默认值（addLast 兜底）
```

> 设计取舍：P6 Nacos 后置处理器用 `addFirst` 是为了"环境变量优先"，但若 Milvus 也 `addFirst`，模式默认值会永远压住 Nacos 下发的 `rag.milvus.uri`，门禁③（动态下发）不可能通过。因此 P7 改为 `addLast` 兜底 + `MILVUS_URI` 单独 `addFirst` 强制覆盖；同时三个 `application.yml` 里原有的静态 `rag.milvus.uri: http://localhost:19531` 已删除（否则本地文件定义同样压住 Nacos），改由注释说明取值链。

### 13.4 Nacos 动态下发与热刷新

Nacos 侧配置样例（dataId `rag-rag.yaml` 给分布式 rag-service；`rag-gateway.yaml` 给单进程 gateway + RAG Bean）：

```yaml
rag:
  milvus:
    uri: http://127.0.0.1:19531
    collection: rag_chunks
    database: default
    shards-num: 1
```

- `database` / `shards-num` 追加进 `MilvusProperties`，仅在**新建 collection** 时生效（`MilvusCollectionManager.ensureCollection` 的 `CreateCollectionReq` 加 `.databaseName(...)` + `.numShards(...)`），既有集合不受影响。
- 热刷新机制：`MilvusConfig#milvusClient` 加 `@RefreshScope` + `@Bean(destroyMethod="close")`；Nacos 变更 → `NacosContextRefresher` 触发 RefreshEvent → `MilvusProperties` 重绑定 → 旧客户端关闭、下次调用重建。
- 日志锚点（实测 2026-10-22）：

```
13:04:43.795 [Nacos Config] Receive Nacos config change: dataId=rag-gateway.yaml, group=DEFAULT_GROUP
13:04:47.649 Refresh keys changed: [rag.milvus.shards-num, milvus.active.uri, rag.milvus.database, rag.milvus.uri]
13:06:41.193 [MilvusConfig] (re)build MilvusClientV2, uri=http://localhost:19531, database=default, collection=rag_chunks, shardsNum=1
13:07:43.556 [MilvusConfig] (re)build MilvusClientV2, uri=http://127.0.0.1:19531, ...   # 复原配置后自动切回
```

- 注意：`@RefreshScope` 是懒重建——刷新后需一次真实调用（如 `/api/health` 或检索）才会看到 `(re)build` 日志，不要以"刷新后立刻无日志"判定失败。
- 注意：gateway 单进程只 `spring.config.import` 了 `rag-gateway.yaml`，所以单进程热刷新实验用 `rag-gateway.yaml`；分布式部署时 rag-service 读 `rag-rag.yaml`，两份 dataId 需同步维护。

### 13.5 门禁实测记录（①–⑧）

**① rag-milvus healthy + 命名卷生效 + 匿名卷 0**
```
docker inspect rag-milvus → status=running health=healthy
  restart=unless-stopped mem=2147483648 nanoCpus=4000000000
  mounts=rag-milvus-data:/var/lib/milvus
docker volume ls -f dangling=true → 6 个，全部非本项目
  kb-milvus-stack-data / kb-minio-data / kb-mysql-data / kb-redis-stack-data
  proj3-test-milvus_proj3-test-milvus-data / rag-agent-prod_rag-nacos-data
```
> `rag-agent-prod_rag-nacos-data` 是历史 compose 项目名前缀遗留的命名卷（非匿名、当前未挂载），按"不删既有命名卷"红线保留，登记于 13.8。

**② 两模式均启动并连通**
- docker 模式（默认）：`[MilvusMode] docker-mode=true ... uri=http://127.0.0.1:19531`，`/api/health` → milvus=UP，E2E **10/10 PASS**（docId=132，approvalId=63）。
- local 模式：`MILVUS_DOCKER_MODE=false` + `MILVUS_EXTERNAL_URI=http://127.0.0.1:19531`（本机无"原本地 Milvus"，用可达实例验证配置链路，避免误连姊妹项目 kb-milvus），`[MilvusMode] docker-mode=false (原本地 Milvus 实例) ...`，`/api/health` → milvus=UP，E2E **10/10 PASS**（docId=134，approvalId=64）。

**③ Nacos 动态下发免重启**：见 13.4 日志锚点，发布 → 58s 内重建 → 检索问答正常（code=0，命中员工手册）→ 复原配置 → 自动 rebuild 回 127.0.0.1:19531。

**④ RAG E2E 全链路 10/10**：docker 模式与 local 模式各跑一次，均 `PASS=10 FAIL=0`（上传→2 chunk→向量化→BM25→混合召回→rerank→问答命中）。

**⑤ 单测零回归**：`mvn -B -q test`（backend 目录）→ **TESTS=182 FAIL=0 ERR=0**（基线 168 + 新增 14：MilvusModeEnvironmentPostProcessorTest 11 + MilvusConfigRefreshTest 3）。

**⑥ 网络自检**
```
rag-milvus  → rag-agent-net
rag-mysql / rag-redis / rag-minio / rag-rabbitmq / rag-seata / rag-nacos → rag-agent-net
姊妹项目 rag-dev-* → rag-dev-net（无交集）
```

**⑦ 文档更新**：本节 + `docs/nacos-container-guide.md` §11 + `SESSION_STATE.md` 基线。

**⑧ 运维脚本**：`scripts/milvus-mode.ps1`（`-Mode status|docker|local|publish`，内置 19531→19092 / 19530→9091 健康端口映射，因 Milvus gRPC 端口无 /healthz）。

**数据完整性（重建前后对照）**
| 指标 | 重建前 | 重建后 |
|------|--------|--------|
| `/v2/vectordb/collections/get_stats` rowCount | 117 | 117 |
| `entities/query` count(*) | 112 | 112 |
| collection | rag_chunks（dim 1024、COSINE、LoadStateLoaded、shardsNum 1） | 同左 |
| 卷占用 `rag-milvus-data` | 300.4M | 300.4M |

### 13.6 运维命令

```powershell
# 只读状态（容器/健康/限额/挂载/网络 + 两端点健康 + Nacos 中 milvus 行）
.\scripts\milvus-mode.ps1
.\scripts\milvus-mode.ps1 -Mode status

# 切到项目容器模式（输出可直接点号加载的环境变量）
.\scripts\milvus-mode.ps1 -Mode docker

# 切到原本地实例模式（默认 127.0.0.1:19530，可用 -Uri 覆盖）
.\scripts\milvus-mode.ps1 -Mode local -Uri http://127.0.0.1:19531

# 向 Nacos 发布 rag.milvus.uri（dataId 默认 rag-rag.yaml，可 -DataId rag-gateway.yaml）
.\scripts\milvus-mode.ps1 -Mode publish -Uri http://127.0.0.1:19531 -DataId rag-gateway.yaml

# 编排侧
docker compose up -d rag-milvus            # 应用编排变更（自动重建）
docker logs --tail 50 rag-milvus
docker stats --no-stream rag-milvus
```

### 13.7 回滚

```powershell
# 1) 代码/编排回滚
git revert <本次P7提交hash>

# 2) 重建容器（卷保留，向量不丢）
docker compose up -d --force-recreate rag-milvus

# 3) 配置回退：不设 milvus.docker-mode（或 -Mode local）即走原本地地址
#    Nacos 侧若已下发 rag.milvus.uri，删除该键或改回原地址即可
```

回滚边界：compose 段仅新增 healthcheck/limits/注释（volumes/ports/network 与 P6 一致）；Java 侧仅 1 个后置处理器 + 1 个注解 + 2 行 collection 参数，revert 后回到 P6 行为；`rag-milvus-data` 卷不受影响。

### 13.8 遗留与风险

1. **本机无"原本地 Milvus"实例**：local 模式默认 19530 在本机会命中姊妹项目 kb-milvus。验证/使用 local 模式时务必用 `MILVUS_EXTERNAL_URI`（或 `-Uri`）指向真实可用的本地实例，避免跨项目读写污染。
2. **`rag-agent-prod_rag-nacos-data` 遗留命名卷**：旧 compose 项目名前缀产生，未挂载、非匿名，按红线未删除；确认无用后可单独 `docker volume rm`（需先备份）。
3. **BM25 索引为进程内内存结构**：新进程启动后 BM25 命中为 0，仅向量召回生效，需本进程内有文档入库后 BM25 才预热；这是既有设计（P7 未改），排查"召回声量低"时先看 `[HybridRetriever] ... BM250片`。
4. **Milvus 限额为硬上限 2GiB**：大批量入库/大数据集时可能触发 OOM 重启；扩容需同步评估宿主 7.6GiB 与姊妹项目余量。
5. **数据卷未做跨机备份**：当前仅同机命名卷；异地容灾需补 `volumes/ rag-milvus-data` 导出流程。

---

## 14. RAG 混合检索 + 重排链路 + 全参数 Nacos 热刷新（P8，2026-10-26）

> 本节记录 P8 交付：**编排零变更**（不新增/不重建容器），全部改动在 Java 侧检索编排 + Nacos 配置 + 运维脚本 + 文档；网络/卷/端口与 P7 完全一致。

### 14.1 目标与范围

| 项 | 内容 |
|---|---|
| 检索链路 | 向量（Milvus 19531/19530）+ BM25（进程内索引）双路召回 → RRF/加权融合 → 内容去重 → BGE-M3 语义重排 → 截取 topN |
| 参数化 | 15 个 `rag.retrieval.*` 参数全部可由 Nacos 下发，**改参数不重启** |
| 可回退 | `rag.retrieval.hybrid.enabled=false` 回到 P7 纯向量基线；`rerank.enabled=false` 关重排 |
| 稳定性 | 三级降级 + 重排熔断：任何一路异常都不阻断问答 |
| 未改动 | Milvus 检索/分块/入库业务语义、审批流、Schema、compose 段 |

### 14.2 参数清单（15 项，默认值与行为）

| 键 | 默认 | 说明 |
|---|---|---|
| `rag.retrieval.hybrid.enabled` | `true` | false = 纯向量（P7 基线） |
| `rag.retrieval.vector.top-k` | `20` | 向量召回条数 |
| `rag.retrieval.bm25.top-k` | `20` | BM25 召回条数 |
| `rag.retrieval.fusion.strategy` | `rrf` | `rrf` 或 `weighted` |
| `rag.retrieval.fusion.alpha` | `0.5` | weighted 时向量权重 |
| `rag.retrieval.fusion.beta` | `0.5` | weighted 时 BM25 权重 |
| `rag.retrieval.rrf-k` | `60` | RRF 平滑常数 |
| `rag.retrieval.rerank.enabled` | `true` | 关闭则融合排序直接截取 |
| `rag.retrieval.rerank.model` | `bge-m3` | 重排实现名（缺失回落 `rag.retrieval.reranker`） |
| `rag.retrieval.reranker` | `demo` | 旧字段兼容（词重叠兜底实现名） |
| `rag.retrieval.rerank.top-n` | `5` | 最终返回片段数 |
| `rag.retrieval.rerank.max-candidates` | `20` | 送重排的候选上限 |
| `rag.retrieval.rerank.breaker-threshold` | `3` | 连续失败多少次打开熔断 |
| `rag.retrieval.rerank.breaker-cooldown-seconds` | `30` | 熔断冷却秒数 |
| `rag.retrieval.fallback.vector-only` | `true` | 融合/混合异常时是否回落纯向量（false 则返回空） |

### 14.3 热刷新链路（为什么不重建 Bean）

```
Nacos（rag-gateway.yaml / rag-rag.yaml）
   └─ Environment（NacosPropertySource，变更即时可见）
        ├─ EnvironmentChangeEvent
        └─ RefreshScopeRefreshedEvent
                     ▼
        RetrievalSettings（`RefreshScope，唯一被重建的 Bean）
        volatile RetrievalParams 快照：整体替换，读端无锁
                     ▼
        HybridRetriever / 融合策略 / 重排器（不重建，每次请求取 current()）
```

- 只有 `RetrievalSettings` + `RetrievalConfigRefreshListener` 参与刷新；`MilvusClient`、BM25 索引、线程池都不重建。
- 取值优先级：`Environment`（Nacos 即时值）> `RetrievalProperties`（重绑定兜底）> 代码默认值。

### 14.4 日志锚点（取证用）

```
[RetrievalConfig] 初始化检索参数: hybrid=true, vectorTopK=20, bm25TopK=20, fusion=rrf(k=60,alpha=0.5,beta=0.5), rerank=true(bge-m3,topN=5,maxCand=20), breaker=3/30s, fallbackVectorOnly=true
[RetrievalConfig] 配置热刷新生效（免重启）: ...
[RetrievalConfig] 参数变更明细: rerank.model bge-m3->no-such-model;
[RetrievalPipeline] query=请假的流程是什么？ hybrid=true 策略=rrf 向量20片 BM2512片 融合32片 耗时196ms top3=[...]
[RetrievalPipeline] 融合内容去重 30 片（多副本同内容），剩余2片
[RetrievalPipeline] 重排完成 rerank=bge-m3 候选2片 前后对比 top3: [...] -> [...] 耗时462ms
[RetrievalPipeline] query=... 最终返回2片 总耗时462ms
```

### 14.5 三级降级 + 重排熔断（实现位置与实测）

| 级别 | 触发 | 行为 | 代码 |
|---|---|---|---|
| L1 单路降级 | 向量通道异常 | 用 BM25 单路结果继续 | `HybridRetriever.recallVector` catch |
| L1 单路降级 | BM25 通道异常 | 用向量单路结果继续 | `HybridRetriever.recallBm25` catch |
| L2 融合降级 | 融合策略异常 | `fallback.vector-only=true` → 纯向量；否则按向量分排序 | `retrieve` catch |
| L2 重排不可用 | `rerank.model` / `reranker` 无匹配实现 | 打 WARN 后返回融合排序（问答不受影响） | `pickRerankProcessor` 返回 null |
| L3 重排熔断 | 重排抛异常连续达 `breaker-threshold` | 熔断 `cooldown` 秒，期间跳过重排零延迟；失败时先用 demo 词重叠兜底 | `Breaker` + `fallbackRerank` |

实测（2026-10-26，gateway 单进程 18180，热发布后未重启）：

```
# 发布 rag.retrieval.rerank.model=no-such-model / rag.retrieval.reranker=no-such-reranker
[RetrievalConfig] 配置热刷新生效（免重启）: ... rerank=true(no-such-model,...)
[RetrievalPipeline] 未找到重排实现 model=no-such-model / reranker=no-such-reranker，降级为融合排序   <-- WARN
# 同一请求仍正常作答：code=0，回复含「OA 提交申请 / 主管审批 / HR 备案」三步
# reset 后自动回到 rerank=bge-m3，无需重启
```

熔断打开路径由单测覆盖：`HybridRetrieverDegradeTest.rerankFails_breakerOpensAfterThreshold_thenSkipsRerank`（连续失败 3 次 → 打开 30s → 期间跳过重排）；同文件另覆盖 `hybridDisabled_fallsBackToVectorOnly`、`vectorChannelFails_bm25SinglePathSurvives`、`hybridDisabledAndVectorFails_fallsBackToBm25WhenAllowed`。

### 14.6 内容去重与摘要窗口（本轮真实故障的根因修复）

**故障现象**：E2E「知识库问答(请假流程)」间歇失败（`kwHit=False`，回答「暂未找到相关资料」），但检索 top1 命中正确片段。

**两层根因（均为「只截前缀」）**：

1. `KnowledgeBaseTool` 片段摘要只取前 120 字；员工手册 chunk0 的「第三章 请假流程」在第 272 字 → 证据完全不可见。
2. `RagSubAgent.buildContext` 的 `CHUNK_MAX_CHARS=300` 同样取前缀 → 摘要模型只看到「完整流程共三步：」，看不到第一步/第二步/第三步 → 时而出「暂未找到」，时而出「分为三步（具体步骤未详细说明）」。

**修复**：

- 新增 `backend/common-core/src/main/java/com/rag/common/util/TextSnippet.java`：`window(content, query, maxLen)` 以 query 关键词（2~6 字由长到短）首次命中位置为锚点开窗（前留 30 字），未命中回退前缀，两端补省略号。
- `KnowledgeBaseTool.snippet` → `TextSnippet.window(content, query, 240)`；`RagSubAgent.buildContext(chunks, query)` → `TextSnippet.window(content, query, 300)`。
- `HybridRetriever` 在融合后、重排前新增 `dedupeByContent`：同内容多副本按 `LinkedHashMap` 保序折叠，保留最高排名那条（日志「融合内容去重 N 片，剩余M片」），把 topN 名额让给真正不同的片段。

**实测效果**：同一问题连续 8 次问答全部返回完整三步（OA 提交 → 主管 1 工作日审批/3 天以上加签 → HR 备案），不再出现「暂未找到」；修复前 helper 复现率为 2/3 失败。

**失败实验（已回滚）**：给召回加 3 倍扩容（`OVER_FETCH_FACTOR=3`）试图提升去重后的多样性，实测把重复副本放大成 60 片、去重后只剩 2 片且 top1 漂移到别的副本，回答反而连续两次「暂未找到」→ 全量回滚，源码无残留。

### 14.7 门禁实测（P8 ①–⑧）

| 门禁 | 结论 | 证据 |
|---|---|---|
| ① 链路生效 | 通过 | `hybrid=true 策略=rrf 向量20片 BM2512片 融合32片` → 去重30→2 → `重排完成 rerank=bge-m3 候选2片` → `最终返回2片` |
| ② Nacos 改参免重启 | 通过 | `hybrid.enabled false->true`、`rerank.model bge-m3->no-such-model` 均打印「配置热刷新生效（免重启）」，全程未重启进程 |
| ③ 降级 + 熔断 | 通过 | 实测「未找到重排实现 → 降级为融合排序」且答问正常；熔断阈值路径由 `HybridRetrieverDegradeTest` 覆盖 |
| ④ E2E 10/10 | 通过 | `scripts/e2e-demo.ps1` 连跑 3 次均 `PASS=10 FAIL=0`（docId=145/147/149），`kwHit=True` |
| ⑤ 单测 | 通过 | `mvn -B -q test` → **216 tests, 0 fail, 0 error**（P7 基线 182 + P8 新增 34） |
| ⑥ 网络/卷自检 | 通过 | 7 个项目容器均仅挂 `rag-agent-net`；命名卷 8 个（含 `rag-milvus-data`）；本项目匿名卷 0 |
| ⑦ 文档 | 通过 | 本节 + `docs/nacos-container-guide.md` §12 + `SESSION_STATE.md` |
| ⑧ 运维脚本 | 通过 | `scripts/rag-retrieval-mode.ps1`（status / hybrid-on / hybrid-off / rerank-on / rerank-off / publish / reset） |

**精度对照（如实记录）**：以 6 条知识库问句在检索层对比「混合+重排」与「纯向量」，两者 `hit`5=6/6`、`MRR=1.0`，即**在当前语料上打平（不劣于纯向量），无法量化出「优于」**。原因是语料被历史 E2E 上传成 86 份同内容「员工手册」副本，任何策略都能命中；混合检索的收益体现在去重后上下文更紧凑（2–3 片 vs 5 片）与 BM25 精确词召回，而非命中率。该语料问题已登记为遗留风险。

### 14.8 运维命令

```powershell
# 查看 15 个参数生效值 + 来源 + 链路判断 + 服务健康
.\scripts\rag-retrieval-mode.ps1 -Mode status

# 关/开混合检索（等价于回退到 P7 纯向量基线 / 恢复）
.\scripts\rag-retrieval-mode.ps1 -Mode hybrid-off
.\scripts\rag-retrieval-mode.ps1 -Mode hybrid-on

# 关/开重排
.\scripts\rag-retrieval-mode.ps1 -Mode rerank-off
.\scripts\rag-retrieval-mode.ps1 -Mode rerank-on

# 任意参数下发（多组用逗号）
.\scripts\rag-retrieval-mode.ps1 -Mode publish -Set 'rag.retrieval.vector.top-k=30','rag.retrieval.fusion.strategy=weighted'

# 移除受管块，恢复 Nacos 原始内容（252 字节）
.\scripts\rag-retrieval-mode.ps1 -Mode reset
```

脚本特性：受管块标记（`# >>> P8 retrieval-mode.ps1 managed block` … `# <<< P8 retrieval-mode.ps1 managed block <<<`）便于增量覆盖与整体撤销；只接受 15 个已知键（拼错即报错）；`status` 会一并打印 `/api/health` 与 Nacos 中检索相关行。

### 14.9 回滚

```powershell
# 方式一（配置级，最快）：关掉新链路即回到 P7 纯向量
.\scripts\rag-retrieval-mode.ps1 -Mode hybrid-off      # 或 reset 全部回落 yml 默认

# 方式二（代码级）：
git revert <P8 提交 hash>
cd backend; mvn -B -q package -DskipTests
# 重启 gateway / 三服务即可；无容器、无卷、无 Schema 变更，向量数据零影响
```

回滚边界：P8 不涉及 compose、容器、数据卷、数据库 Schema；revert 后 `rag.retrieval.*` 键无绑定类则被忽略，走代码默认值。Milvus 集合 `rag_chunks` 与向量数据不受影响。

### 14.10 遗留与风险

1. **语料重复副本**：库内 86 份同内容「员工手册」（历史 E2E 每次上传累积），去重后有效片段仅 2 片，导致检索指标饱和、精度对照无法区分策略。建议后续在 ingest 层加**内容哈希去重**（同一 owner 同 hash 直接复用 docId），本次未做（超出 P8 范围）。
2. **BM25 索引为进程内内存结构**：新进程启动后 BM25 命中为 0，需本进程内先有文档入库/预热；排查「混合检索像纯向量」时先看日志 `BM250片`。
3. **重排依赖 Ollama bge-m3**：Ollama 不可用时走熔断+降级，问答仍可用但排序质量下降；生产建议把重排服务独立部署并加超时。
4. **参数热刷新只覆盖单进程**：gateway 单进程只订阅 `rag-gateway.yaml`；分布式三进程部署时需对 `rag-rag.yaml`、`rag-agent.yaml` 同步下发。
5. **评测集与语料脱节**：`eval/demo.json` 的 `expectedDocIds` 仍指向历史种子 docId（1/2/3），当前库内已不存在，`POST /api/eval/run` 的 KB 指标恒为 0；P8 的精度证据改用检索层 A/B 脚本，评测集需后续按真实语料重建。

---

## 15. P9：文档摄入哈希去重 + BM25 持久化（2026-10-30）

> 目标：收口 P8 遗留风险 1、2 —— ①重复上传同内容文档导致库内累积内容副本（检索指标饱和）；②BM25 索引纯进程内，重启归零、混合检索退化成纯向量。改造只落在**摄入层与索引层**，不动 P8 检索/融合/重排/热刷新链路，不动 Milvus 集合结构。

### 15.1 链路总览

~~~text
POST /api/docs/upload
  └─ 解析文本 → 文档全文 sha256
       ├─ 命中存活文档且未开 force → 直接返回既有 DocDTO（duplicate=true/foldedChunks=0）
       │    不写 MinIO、不建 documents 行、Milvus 与 BM25 均不新增切片
       └─ 未命中 → 分块 → 切片级折叠（精确 hash 或 3-gram Jaccard ≥ 阈值，重编号 0..n-1）
            → Milvus 向量入库 + BM25 索引
            → 登记册落盘 data/ingest/doc-hashes.tsv
            → BM25 快照落盘 data/bm25/bm25-index.tsv
~~~

两级去重：**文档级**（全文 hash，整篇跳过）+ **切片级**（chunk 文本 hash/近似相似度，篇内折叠）。相似度折叠解决「同段正文换标点后 hash 不同」的漏判。

### 15.2 BM25 持久化选型

| 方案 | 结论 | 理由 |
| --- | --- | --- |
| 本地文件快照（**采用**） | ✅ | 零新增依赖/容器、原子替换、与当前单进程 gateway 形态一致；恢复只需一次磁盘读（143 片 17ms） |
| Redis / MySQL 存索引 | ❌ | 新增 Schema 与读写放大，检索路径引入网络 RTT，违背「不改业务链路」 |
| 启动时从 Milvus 全量反查重建 | 兜底（POST /internal/bm25/rebuild） | 需重新分词全部切片（143 片 115ms），语料大后成本线性上升，适合快照损坏/迁移 |

快照格式（TSV，首行元数据，正文 base64url 避免制表符/换行污染）：

~~~text
#BM25PERSIST   v1   rows=143   version=deef5eb4dc6d   at=2026-10-30T20:18:41
157   0   <base64url(title)>   <base64url(content)>
~~~

version = 快照内容 sha256 前 12 位；写入用临时文件 + ATOMIC_MOVE，进程被杀不会留半截文件。

登记册 data/ingest/doc-hashes.tsv（表头 #INGESTDEDUP）：docId / owner(base64) / 文档hash / 切片hash列表 / 登记时间，同样原子写。查找时校验「文档仍存活」，已软删/已清除的登记自动摘除 —— 因此**软删除后可重新上传同一文档**（E2E 第 6 步依赖此语义）。

### 15.3 配置项

| 键 | 默认 | 环境变量 | 说明 |
| --- | --- | --- | --- |
| rag.ingest.dedup.enabled | true | RAG_INGEST_DEDUP_ENABLED | 关 = 完全回退 P8（不去重/不登记/不落盘） |
| rag.ingest.dedup.force | false | RAG_INGEST_DEDUP_FORCE | true = 重复文档强制重新摄入 |
| rag.ingest.dedup.chunk-similarity-threshold | 0.98 | RAG_INGEST_DEDUP_CHUNK_SIM | 切片近似折叠阈值（Jaccard，clamp 0.5–1.0） |
| rag.ingest.dedup.dir | data/ingest | RAG_INGEST_DEDUP_DIR | 登记册目录 |
| rag.bm25.persist.enabled | true | RAG_BM25_PERSIST_ENABLED | 关 = 纯内存（P8 行为） |
| rag.bm25.persist.dir | data/bm25 | RAG_BM25_PERSIST_DIR | 快照目录 |

四个开关键均可经 Nacos 下发（rag-gateway.yaml / rag-rag.yaml）**免重启**生效：服务每次读取时实时取 Environment 值，不依赖 @RefreshScope；实测下发后 1–2 秒内下一次上传即按新开关执行。

### 15.4 代码落点

| 文件 | 作用 |
| --- | --- |
| backend/rag-service/src/main/java/com/rag/rag/ingest/IngestDedupService.java | 哈希/相似度折叠/命中查找/登记（documentHash、chunkHash、findLiveDuplicate、foldChunks、register/unregister） |
| backend/rag-service/src/main/java/com/rag/rag/ingest/DocHashStore.java | 登记册 TSV 读写（原子替换；开关关闭时不登记不落盘） |
| backend/rag-service/src/main/java/com/rag/rag/retrieve/Bm25PersistStore.java | 快照 save/load + 版本号 |
| backend/rag-service/src/main/java/com/rag/rag/retrieve/Bm25Index.java | 新增 @PostConstruct restoreFromDisk()、rebuild(rows)、size()、indexVersion()；索引变更即落盘 |
| backend/rag-service/src/main/java/com/rag/rag/doc/DocService.java | 上传入口文档级拦截；reindexFromMinio(doc, 预解析文本, 预计算hash) 做折叠+登记；软删/清除注销登记 |
| backend/rag-service/src/main/java/com/rag/rag/internal/InternalRagController.java | 新增 POST /internal/bm25/rebuild、GET /internal/bm25/status（需 X-Internal-Token；经网关还需用户态 X-Auth-Token） |
| backend/common-core/src/main/java/com/rag/common/dto/response/DocDTO.java | 新增 duplicate / duplicateOfDocId / foldedChunks（向后兼容） |
| scripts/rag-retrieval-mode.ps1 | 新增 dedup-on/off、bm25-persist-on/off、bm25-index-rebuild；status 增列 4 键与索引/登记册实况 |

日志锚点：[IngestDedup]（登记册加载、重复文档拦截、chunk 级去重折叠、登记文档）；[Bm25Persist]（索引加载完成 …切片数/版本/耗时、索引落盘完成 …）。

### 15.5 门禁实测（2026-10-30）

| 门禁 | 结果 | 证据 |
| --- | --- | --- |
| ① 重复上传拦截 | 通过 | 同一 员工手册.txt 二次上传：duplicate=true、duplicateOfDocId=157，Milvus 计数不变；日志「重复文档拦截 … 跳过入库：不写 MinIO / 不建文档行 / Milvus 与 BM25 不新增切片」 |
| ② 切片级折叠 | 通过 | 同段 600 字正文重复 3 次的文档：原始 4 片 → 入库 2 片，foldedChunks=2；日志「chunk 级去重折叠 2 片（原始 4 → 入库 2，阈值 Jaccard≥0.98）」 |
| ③ 重启加载且命中一致 | 通过 | 重启前后同一问句 BM25=4 片、top3 与重排结果逐项一致（157:0 / 59:0 / 158:1）；启动日志「索引加载完成…切片数=4 版本=1a05d738d4de 耗时=3ms」；全量重建后 143 片重启加载 17ms |
| ④ 双开关关闭回退 P8 | 通过 | dedup=false + persist=false 后再次上传：dup=false、新 docId=159、Milvus +2，且日志再无落盘/登记，两个 data 文件 mtime 保持 20:14:36 不变 |
| ⑤ 单测零回归 | 通过 | mvn -B -o test：**252**（基线 216 + 新增 36），FAIL=0 ERR=0 SKIP=0 |
| ⑥ 网络/匿名卷 | 通过 | 7 个 rag-* 容器 healthy 且仅挂 rag-agent-net；rag-milvus 仅挂命名卷 rag-milvus-data；本项目匿名卷 0 |
| ⑦ 存量兼容 | 通过 | 存量 143 片向量与 rag_chunks 结构未变；bm25-index-rebuild 反查全量重建 143 片（115ms），旧文档问句恢复命中，无需重新向量化 |
| ⑧ 运维脚本 | 通过 | status 打印 19 键生效值+来源、indexedChunks/indexVersion/persistEnabled、registeredDocs；dedup-off/on、bm25-persist-off/on、bm25-index-rebuild 均实测生效 |
| ⑨ 文档 | 通过 | 本节 + docs/nacos-container-guide.md §12 + docs/adr/ADR-02-bm25-persistence.md + SESSION_STATE.md |

**E2E**：scripts/e2e-demo.ps1（base 18180）连跑 3 次，RUN1/RUN2/RUN3 均 PASS=10 FAIL=0 EXIT=0。第 2、3 次上传员工手册走「重复命中」分支仍返回 status=PROCESSED，证明去重不破坏既有 API 契约。

### 15.6 运维命令

~~~powershell
# 查看 19 个键 + P9 两开关 + 进程内索引/登记册实况（运行态需用户态 token）
$tok = (Invoke-RestMethod -Uri 'http://127.0.0.1:18180/api/auth/login' -Method Post `
  -ContentType 'application/json' -Body '{"userId":"alice","password":"rag123456"}').data.token
.\scripts\rag-retrieval-mode.ps1 -Mode status -UserToken $tok

# 关/开去重（关闭即 P8 行为：允许重复入库）
.\scripts\rag-retrieval-mode.ps1 -Mode dedup-off
.\scripts\rag-retrieval-mode.ps1 -Mode dedup-on

# 关/开 BM25 持久化
.\scripts\rag-retrieval-mode.ps1 -Mode bm25-persist-off
.\scripts\rag-retrieval-mode.ps1 -Mode bm25-persist-on

# 从 Milvus 全量重建 BM25 索引并落盘（快照损坏/迁移/首次上线）
.\scripts\rag-retrieval-mode.ps1 -Mode bm25-index-rebuild -UserToken $tok

# 移除受管块，恢复 Nacos 原始 252 字节
.\scripts\rag-retrieval-mode.ps1 -Mode reset
~~~

手工核验：

~~~powershell
Get-Content .\data\ingest\doc-hashes.tsv -TotalCount 1   # #INGESTDEDUP v1 entries=N
Get-Content .\data\bm25\bm25-index.tsv -TotalCount 1     # #BM25PERSIST v1 rows=N version=xxx
~~~

> 脚本注意：Nacos 单机也有约 1s 读后写延迟，连续两次下发后立即回读会拿到上一版（曾导致受管块丢键）。脚本已内置「发布后回读长度一致」重试（最多 10×300ms）。

### 15.7 回滚

~~~powershell
# 配置级（最快，不重启、不动数据）
.\scripts\rag-retrieval-mode.ps1 -Mode dedup-off
.\scripts\rag-retrieval-mode.ps1 -Mode bm25-persist-off
# 或设 RAG_INGEST_DEDUP_ENABLED=false、RAG_BM25_PERSIST_ENABLED=false

# 代码级
git revert <P9 提交 hash>
cd backend; mvn -B -q package -DskipTests
# 重启 gateway / 三服务
~~~

回滚边界：P9 不涉及 docker-compose、容器、数据卷、数据库 Schema、Milvus 集合结构；data/ 两个文件即使保留也不会被旧代码读取（可安全删除）。已折叠的切片不会因回滚而恢复，但向量与检索结果不受影响。

### 15.8 遗留与风险

1. **登记册与快照都是全量重写**：每次登记/注销重写整份 doc-hashes.tsv（当前 2 条可忽略），BM25 快照每次索引变更整份重写（143 片约 7KB/13ms）。文档量上万后需改追加 + 压缩/分段。
2. **去重按 owner 隔离**：不同用户上传同一文件各留一份（符合租户预期），跨用户复用向量尚未实现。
3. **相似度阈值保守**：0.98 只折叠几乎逐字相同的切片；若需折叠「近似段落」可下调阈值，代价是可能误伤。
4. **快照不含序列化倒排**：只存正文，加载后重建倒排（17ms/143 片）；语料规模上去后应改存倒排结构。
5. **回收站撤销不恢复登记**：compensateSoftDelete/compensatePurge 只做注销；当前回收站无「恢复」入口，故未实现恢复登记。
