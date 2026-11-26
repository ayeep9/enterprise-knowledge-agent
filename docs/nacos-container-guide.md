# Nacos 容器化部署指南（P6）

> 适用分支：`feature/distributed-agent`　｜　最后验证：2026-10-21
> 相关文件：`docker-compose.yml`（rag-nacos 服务）、`docker-compose.nacos-mysql.yml`（MySQL 覆盖）、
> `scripts/nacos-mode.ps1`（双模式开关）、`backend/common-core/.../NacosModeEnvironmentPostProcessor.java`

## 1. 目标与结论

P6 之前 Nacos 是「本地 `D:\Nacos` 独立进程」兜底，与其它中间件（MySQL/Redis/MinIO/Milvus/RabbitMQ/Seata）的容器化程度不一致。
本次把 Nacos 收编进项目编排，达到：

| 目标 | 实现 | 状态 |
| --- | --- | --- |
| 与既有 7 个容器同网络 | `rag-nacos` 接入项目私有网络 `rag-agent-net` | ✅ |
| 持久化、无匿名卷 | 命名卷 `rag-nacos-data` → `/home/nacos/data`（内嵌 Derby + 控制台账号） | ✅ |
| 端口不扰动存量 | 宿主端口保持 18848/18849/19848/19849/17848，容器内部改用官方默认 8848/8080/9848/9849/7848 | ✅ |
| 可回退、可切换 | `nacos.docker-mode` 开关：true=项目容器 / false=外部独立 Nacos | ✅ |
| Sentinel 规则仍持久化 | `SENTINEL_GROUP` 两条规则存同一 Nacos（未改动规则代码） | ✅ |
| 业务零变更 | 仅配置注入层，RAG/审批/锁/Feign/SSE/MQ 代码未动 | ✅ |

关键取舍：**容器内部端口用 Nacos 官方默认 8848**，宿主端口维持 18848。这样容器日志、Nacos 自带页面、
社区文档、镜像默认健康检查全部对得上；而宿主机侧所有既有脚本、文档、姊妹项目规避策略零改动。

## 2. 容器编排

```yaml
rag-nacos:
  image: docker.1panel.live/nacos/nacos-server:v3.0.2
  container_name: rag-nacos
  restart: unless-stopped
  environment:
    MODE: standalone
    NACOS_APPLICATION_PORT: "8848"     # main（SDK gRPC = 9848）
    NACOS_CONSOLE_PORT: "8080"         # Nacos 3.x 控制台独立端口
    JVM_XMS: 512m
    JVM_XMX: 512m
    JVM_XMN: 256m
    NACOS_AUTH_ENABLE: "false"         # 与既有匿名客户端一致
    # 鉴权令牌仅用于满足镜像启动校验，不对外暴露
  ports:
    - "18848:8848"   # 主端口 / v1·v3 admin API
    - "18849:8080"   # 控制台（Root 上下文）
    - "19848:9848"   # SDK gRPC
    - "19849:9849"   # 集群 gRPC
    - "17848:7848"   # raft
  volumes:
    - rag-nacos-data:/home/nacos/data
  healthcheck:
    test: ["CMD-SHELL", "curl -fsS -o /dev/null http://127.0.0.1:8080/ || exit 1"]
```

要点：

- **两个上下文路径不同**：主端口 18848 的 API 前缀是 `/nacos/`（如 `/nacos/v3/admin/...`）；
  控制台端口 18849 是 Root 上下文（如 `/v3/console/server/state`、`/v3/auth/user/login`）。排障时最容易踩这条。
- **健康检查打 8080 而不是 8848**：控制台起来时 main 已就绪，且 8080 首页稳定返回 200，不依赖鉴权。
- **`NACOS_AUTH_ENABLE=false` 只关 SDK 鉴权**：控制台登录仍生效（Nacos 3 中 console auth 独立），
  首次部署需要用 admin 初始化接口建账号（见 §4.2）。

## 3. 启动 / 停止 / 重建

所有命令在项目根目录 `D:\C_Userfiles\desktop\DSH\agent` 下、PowerShell 中执行。

```powershell
# 首次启动或重建（保留命名卷，配置与账号不丢）
docker compose up -d rag-nacos
docker compose up -d --force-recreate rag-nacos   # 改端口/环境变量后必须 force-recreate

# 状态 / 日志
docker ps --filter name=rag-nacos --format '{{.Status}} | {{.Ports}}'
docker inspect rag-nacos --format '{{.State.Health.Status}} restarts={{.RestartCount}}'
docker logs --tail 120 rag-nacos
docker exec -it rag-nacos sh

# 只重启（数据不丢）
docker restart rag-nacos

# 删除容器但保留数据（下次 up 自动重建）
docker compose rm -sf rag-nacos
```

> ⚠️ 任何 `down -v`、`docker volume rm rag-nacos-data` 都会**清空配置中心数据**，执行前必须备份（§6）。

## 4. 访问与账号

### 4.1 端点

| 用途 | 地址 |
| --- | --- |
| 控制台 | http://127.0.0.1:18849/ |
| 主 API / v3 admin | http://127.0.0.1:18848/nacos/... |
| SDK gRPC | 127.0.0.1:19848 |
| 健康（控制台） | http://127.0.0.1:18849/v3/console/server/state |

### 4.2 首次初始化 admin 账号

空卷首次启动时没有账号，登录接口会返回 500。初始化一次即可（数据落卷，后续重建不需要再做）：

```powershell
# 建账号（password 可换成自己的强口令，账号名固定 nacos）
Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:18849/v3/auth/user/admin' -Body @{ password = 'nacos' }

# 登录拿 token（tokenTtl 默认 18000 秒）
$token = (Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:18849/v3/auth/user/login' -Body @{ username = 'nacos'; password = 'nacos' }).accessToken
```

### 4.3 常用查询（v3 admin，需 token）

```powershell
# 配置列表（当前 5 条：3 个服务 yaml + 2 条 Sentinel 规则）
Invoke-RestMethod "http://127.0.0.1:18848/nacos/v3/admin/cs/config/list?pageNo=1&pageSize=20&namespaceId=public&accessToken=$token"

# 服务注册列表（无服务运行时 totalCount=0，属正常：注册是临时态）
Invoke-RestMethod "http://127.0.0.1:18848/nacos/v3/admin/ns/service/list?pageNo=1&pageSize=20&namespaceId=public&accessToken=$token"
```

> Nacos 3.0 已移除 v1 接口（`/nacos/v1/cs/configs` 返回 410/404）。存量脚本若调用 v1，请迁移到 v3 admin，
> 或改用控制台导出。

## 5. 双模式开关：`nacos.docker-mode`

### 5.1 语义

| 取值 | 目标 Nacos | 默认地址 | 适用场景 |
| --- | --- | --- | --- |
| `true`（默认） | 项目容器 `rag-nacos` | `127.0.0.1:18848` | 日常开发、CI、本机全栈 |
| `false` | 外部独立 Nacos（非本项目 compose 管理） | `127.0.0.1:8848` | 接入公司测试/生产配置中心、多项目共享 Nacos |

### 5.2 实现原理

`spring.config.import: optional:nacos:xxx.yaml` 在 **config-data 阶段**解析，早于 `application.yml` 属性装配。
因此不能靠 yml 里的占位符切换地址，必须有更早的钩子：

```text
backend/common-core/src/main/java/com/rag/common/config/NacosModeEnvironmentPostProcessor.java
  implements EnvironmentPostProcessor, Ordered
  order = HIGHEST_PRECEDENCE + 5   // 早于 ConfigDataEnvironmentPostProcessor(+10)
```

它读取系统属性/环境变量，把最终地址以最高优先级写入三个键：

| 写入键 | 作用 |
| --- | --- |
| `spring.cloud.nacos.server-addr` | 配置中心 + 注册发现 |
| `sentinel.nacos.server-addr` | Sentinel 规则数据源（与配置中心同源） |
| `nacos.active.addr` / `nacos.docker-mode` | actuator 回显与排障 |

优先级：`NACOS_SERVER_ADDR`（显式覆盖，兼容旧用法） > 模式地址（`NACOS_DOCKER_ADDR` / `NACOS_EXTERNAL_ADDR`） > 默认值。

三个服务的 yml 顶层只做**声明**（便于 `/actuator/env` 查看）：

```yaml
nacos:
  docker-mode: ${NACOS_DOCKER_MODE:true}
  docker:
    addr: ${NACOS_DOCKER_ADDR:127.0.0.1:18848}
  external:
    addr: ${NACOS_EXTERNAL_ADDR:127.0.0.1:8848}
```

### 5.3 使用

```powershell
# 容器模式（默认，可省略）
. .\scripts\nacos-mode.ps1 -Mode docker

# 切外部 Nacos
. .\scripts\nacos-mode.ps1 -Mode external                       # 默认 127.0.0.1:8848
. .\scripts\nacos-mode.ps1 -Mode external -Addr 10.0.0.8:8848   # 指定地址

# 只看两个端点通不通，不改环境变量
.\scripts\nacos-mode.ps1 -Mode status
```

脚本用**点号加载**（`. `）才能在当前会话留下环境变量；直接运行只影响子进程。
等价的手工写法：

```powershell
$env:NACOS_DOCKER_MODE = 'false'
$env:NACOS_EXTERNAL_ADDR = '127.0.0.1:8848'
# 或一次性 JVM 参数：-Dnacos.docker-mode=false -Dnacos.external.addr=127.0.0.1:8848
```

启动日志会打印实际生效值，**这是最快的验证点**：

```text
[NacosMode] docker-mode=false (外部独立 Nacos) server-addr=127.0.0.1:8848
```

> 注意：容器内运行服务时（服务自身也容器化），`docker-mode=true` 的 127.0.0.1 指向服务自身容器，
> 应改用 `NACOS_SERVER_ADDR=rag-nacos:8848`（内网服务名 + 容器内部端口）。这是目前唯一需要手工覆盖的场景。

## 6. 持久化、备份与恢复

### 6.1 持久化边界

| 内容 | 位置 | 随卷持久化 |
| --- | --- | --- |
| 配置（3 个 yaml + 2 条 Sentinel 规则） | `/home/nacos/data/derby-data` | ✅ |
| 控制台账号 | 同上（auth 表） | ✅ |
| 服务注册（临时态） | 内存 + `/home/nacos/data/naming` 快照 | 重启后由客户端重新注册，快照不保证保留 |
| 日志 | 容器内 `/home/nacos/logs`（未挂卷） | ❌（容器重建即丢，排障请先 `docker logs`） |

### 6.2 备份 / 恢复（推荐 tar 卷）

```powershell
$ts = Get-Date -Format 'yyyyMMdd-HHmmss'
New-Item -ItemType Directory -Force -Path .\logs\nacos-backup | Out-Null

# 备份（不停机；Derby 会短暂持有文件锁，建议在低峰执行）
docker run --rm --mount 'type=volume,source=rag-nacos-data,target=/from' `
  --mount "type=bind,source=$((Get-Location).Path -replace '\\','/')/logs/nacos-backup,target=/to" `
  docker.1panel.live/library/alpine:3.20 sh -c "cd /from && tar czf /to/rag-nacos-data-$ts.tar.gz ."

# 恢复：先删卷再用空卷解包（会覆盖现有数据！）
docker compose rm -sf rag-nacos
docker volume rm rag-nacos-data
docker volume create rag-nacos-data
docker run --rm --mount 'type=volume,source=rag-nacos-data,target=/to' `
  --mount "type=bind,source=$((Get-Location).Path -replace '\\','/')/logs/nacos-backup,target=/from" `
  docker.1panel.live/library/alpine:3.20 sh -c "cd /to && tar xzf /from/rag-nacos-data-<时间戳>.tar.gz"
docker compose up -d rag-nacos
```

> 备份文件在 `logs/nacos-backup/`（`logs/` 已被 `.gitignore` 排除，不入库）。
> Derby 数据文件多为预分配，压缩率极高（实际 729MB → 约 360KB），属正常现象。

### 6.3 与 MySQL 的取舍

内嵌 Derby 的优点：零依赖、开箱即用、单项目足够（本项目配置量 < 10 条）。
缺点是单写、无法多实例共享。需要「多项目共享配置中心」时再用 MySQL（§7）。

## 7. 可选：Nacos 持久化切 MySQL（复用 rag-mysql）

默认不启用。启用步骤：

```powershell
# 1) 建库（表结构由 Nacos 镜像自带 mysql-schema.sql 提供）
docker exec rag-mysql mysql -uroot -p${env:MYSQL_ROOT_PASSWORD} -e "CREATE DATABASE IF NOT EXISTS nacos_config DEFAULT CHARSET utf8mb4;"
docker cp rag-nacos:/home/nacos/conf/mysql-schema.sql .\logs\mysql-schema.sql
docker exec -i rag-mysql mysql -uroot -p${env:MYSQL_ROOT_PASSWORD} nacos_config < .\logs\mysql-schema.sql

# 2) 带覆盖文件重建（复用 rag-mysql，不新增数据卷）
docker compose -f docker-compose.yml -f docker-compose.nacos-mysql.yml up -d --force-recreate rag-nacos

# 3) 回退 Derby
docker compose up -d --force-recreate rag-nacos
```

- 覆盖文件：`docker-compose.nacos-mysql.yml`（`SPRING_DATASOURCE_PLATFORM=mysql` + `MYSQL_SERVICE_*`）
- 切换后端**不会自动迁移**已有配置：切换前用 v3 admin 导出，或备份 Derby 卷。
- 回滚后原 `rag-nacos-data` 卷仍在，Derby 老数据可继续使用。

## 8. 故障排查

| 现象 | 常见原因 | 处理 |
| --- | --- | --- |
| 容器 `unhealthy` 但进程在跑 | 8080 未就绪（启动 30~60s）或 JVM 内存不足 | `docker logs` 看 `OutOfMemoryError`；调 `JVM_XMX`，确认宿主余量（本项目 7.6GiB 共享） |
| 启动即退出，日志含 `NACOS_AUTH_TOKEN` | 镜像强制校验鉴权三件套 | 三个 env 必须非空且 token 为 ≥32 字节 Base64 |
| 8899/8858 端口被占？ | 本项目容器内是 8848/8080，若宿主被其它 Nacos 占 18848 | `Get-NetTCPConnection -LocalPort 18848` 查占用，改宿主映射或停冲突实例 |
| 登录 500 `No static resource` | 上下文路径写错 | 控制台用 `18849` + `/v3/...`；主端口用 `18848` + `/nacos/v3/...` |
| 登录 500（无 message） | 空卷未初始化 admin | 执行 §4.2 初始化 |
| 服务启动报 `Connection refused` / `nacos-client retry` | Nacos 未起或模式地址错 | `[NacosMode]` 日志确认地址；`nacos-mode.ps1 -Mode status` 探测 |
| `docker exec` 后 `mysql-schema.sql` 不存在 | 镜像路径差异 | `docker exec rag-nacos ls /home/nacos/conf` 确认后调整 |
| Derby `db.lck` 冲突 | 同卷被两个容器同时挂载 | 确保只有 `rag-nacos` 使用该卷；删临时容器 |

## 9. 本次门禁实测记录（2026-10-21）

| 门禁 | 结果 | 证据 |
| --- | --- | --- |
| ① 只读自检 | ✅ | 7 容器 healthy；8 命名卷；匿名卷 0；18180-18182 空闲 |
| ② compose 新增 rag-nacos | ✅ | `docker-compose.yml`（8848/8080 内部端口 + 卷 + healthcheck + restart） |
| ③ healthy + 控制台 + 持久化 | ✅ | `healthy`、`/v3/console/server/state` version=3.0.2、重启后配置仍 5 条、admin 可登录 |
| ④ 双模式切换 | ✅ | `docker-mode=true`→18848 注册成功；`=false`→外部 8848 注册成功（见 §5.3 日志） |
| ⑤ Sentinel/注册/配置 | ✅ | 2 条 `SENTINEL_GROUP` 规则仍在；服务列表随客户端注册/下线变化 |
| ⑥ 单测零回归 + 新增单测 | ✅ | `mvn -B test`：168（基线 160 + Nacos 模式 8），全绿 |
| ⑦ E2E 10/10 | ✅ | `scripts/e2e-demo.ps1`（gateway local 模式，容器 Nacos 在跑） |
| ⑧ 文档 | ✅ | 本文件 + `docs/docker-isolation.md` §12 + `SESSION_STATE.md` |
| ⑨ 提交范围 | ✅ | 仅 compose/yml/脚本/文档/公共配置类 |
| ⑩ push + 回执 | ✅ | commit 见回执；推 `feature/distributed-agent` |

## 10. 回滚

```powershell
# 代码/配置回滚
git revert <P6 commit>            # 或 git reset --hard <P6前一个commit>（仅本地）
docker compose up -d --force-recreate rag-nacos   # 恢复旧 compose 定义

# 彻底清理（会丢配置，先备份）
docker compose rm -sf rag-nacos
docker volume rm rag-nacos-data
```

回滚后仍可用「本地 `D:\Nacos`」兜底：本地 Nacos 监听 18848/18849 与容器模式地址一致，
因此 `nacos.docker-mode=true`（默认）在容器停止、本地 Nacos 启动时同样可用，业务侧无需改配置。

## 11. Milvus 向量库配置下发（P7，2026-10-22）

> 目的：向量库连接参数不写死在 jar 里，由 Nacos 下发；改地址/库名/分片数无需重启服务。容器侧编排与双模式细节见 [docs/docker-isolation.md](docker-isolation.md) §13。

### 11.1 配置项

| 配置键 | 含义 | 默认 | 生效时机 |
|--------|------|------|----------|
| `rag.milvus.uri` | Milvus 地址（含协议） | 由 `milvus.docker-mode` 推导：true → `http://127.0.0.1:19531`；false → `http://127.0.0.1:19530` | 热生效（`@RefreshScope` 重建客户端） |
| `rag.milvus.collection` | 集合名 | `rag_chunks` | 热生效（下次取用） |
| `rag.milvus.database` | 数据库名 | `default` | 新建集合生效 |
| `rag.milvus.shards-num` | 分片数 | `1` | 新建集合生效 |
| `rag.milvus.connect-timeout-ms` | 连接超时 | `5000` | 重建客户端生效 |
| `milvus.docker-mode` / `MILVUS_DOCKER_MODE` | 双模式开关 | `true` | 启动时（也可用 `MILVUS_URI` 强制覆盖地址） |

### 11.2 Nacos dataId 与内容

两个 dataId 分别服务不同进程，**内容需同步维护**：

| dataId | 使用方 |
|--------|--------|
| `rag-gateway.yaml` | gateway 单进程（本地直跑 demo / 开发），RAG Bean 与 Milvus 客户端都在该进程 |
| `rag-rag.yaml` | 分布式部署下的 rag-service 独立进程 |

```yaml
rag:
  meta:
    config-source: rag-nacos-container
    published-at: "2026-10-22"
  milvus:
    uri: http://127.0.0.1:19531
    collection: rag_chunks
    database: default
    shards-num: 1
```

> 容器内进程若要写容器名地址，用 `http://rag-milvus:19530`（application-docker.yml 已是该值）。

### 11.3 发布与生效验证

```powershell
# 方式一：脚本发布（自动合并到已有 rag: 层级，缺段则补齐）
.\scripts\milvus-mode.ps1 -Mode publish -Uri http://127.0.0.1:19531 -DataId rag-gateway.yaml

# 方式二：Nacos v1 配置接口（3.0.2 实测仍可用；v1 的 config list 接口已 410）
#   POST http://127.0.0.1:18848/nacos/v1/cs/configs
#   dataId=rag-gateway.yaml&group=DEFAULT_GROUP&type=yaml&content=<YAML>
```

生效判据（服务日志）：

```
[Nacos Config] Receive Nacos config change: dataId=rag-gateway.yaml, group=DEFAULT_GROUP
Refresh keys changed: [rag.milvus.shards-num, milvus.active.uri, rag.milvus.database, rag.milvus.uri]
[MilvusConfig] (re)build MilvusClientV2, uri=http://localhost:19531, database=default, collection=rag_chunks, shardsNum=1
```

- 注意：`@RefreshScope` 为**懒重建**，刷新后需一次真实调用（`/api/health`、检索问答）才会打印 `(re)build`；只看"发布后立刻无日志"会误判。
- 注意：单进程 gateway 只订阅 `rag-gateway.yaml`（`spring.config.import`），验证热刷新时不要发到 `rag-rag.yaml`。

### 11.4 地址优先级（与 Nacos 的关系）

```
MILVUS_URI（环境变量/系统属性，强制覆盖，addFirst）
  > Nacos 下发的 rag.milvus.uri
  > application.yml / application-docker.yml
  > milvus.docker-mode 推导的兜底值（addLast，仅当上述全为空）
```

因此：**Nacos 能覆盖模式默认值**（这是门禁③的前提）；若要临时强制指向某个实例，用 `MILVUS_URI` 而不是改 Nacos。

### 11.5 回滚

1. Nacos 侧删除 `rag.milvus` 段（或改回原地址）→ 服务自动回到模式默认地址，无需重启。
2. 需要彻底回退到 P7 前行为：`git revert <P7 提交>` + `docker compose up -d --force-recreate rag-milvus`（卷保留，向量不丢）。


---

## 12. 检索参数热刷新（P8，2026-10-26）

> P8 让 RAG 检索链路的 15 个参数全部可由 Nacos 下发，**改参数不重启**；本节说明「发到哪个 dataId、怎么发、怎么确认生效、怎么撤销」。

### 12.1 两个 dataId 的分工

| dataId | 谁在用 | 影响范围 |
|---|---|---|
| `rag-gateway.yaml` | gateway 单进程（`scanBasePackages` 复用 rag-service 检索 Bean） | 本机 18180 单进程 / 前端联调 |
| `rag-rag.yaml` | rag-service 独立进程（18082/P8 基线 18182） | 分布式部署的检索服务 |
| `rag-agent.yaml` | agent-service 独立进程 | 子代理侧（读取同一批 `rag.retrieval.*` 默认值） |

要点：**gateway 单进程只订阅 `rag-gateway.yaml`**（实测 `[Nacos Config] Listening config: dataId=rag-gateway.yaml`），因此 local 模式做热刷新实验必须发 `rag-gateway.yaml`；分布式三进程需分别下发。

### 12.2 发布方式（两种，等价）

```powershell
# 方式一：运维脚本（推荐，带受管块与参数校验）
.\scripts\rag-retrieval-mode.ps1 -Mode publish -Set 'rag.retrieval.vector.top-k=30'

# 方式二：直接调 Nacos v1 OpenAPI（3.0.2 仍可用；v1 的 config list 已 410）
# 下面 $yaml 为完整 yaml 文本（含 rag.retrieval.* 层级），需 --data-urlencode 编码
curl.exe -s -X POST "http://127.0.0.1:18848/nacos/v1/cs/configs" --data-urlencode "dataId=rag-gateway.yaml" --data-urlencode "group=DEFAULT_GROUP" --data-urlencode "tenant=" --data-urlencode "type=yaml" --data-urlencode "content=$yaml"
```

脚本会在内容中插入受管块：

```yaml
# >>> P8 retrieval-mode.ps1 managed block (auto-replaced) >>>
rag:
  retrieval:
    hybrid:
      enabled: true
# <<< P8 retrieval-mode.ps1 managed block <<<
```

`-Mode reset` 会整块移除受管块，把 dataId 恢复为原始内容（实测 443 字节 → 252 字节）。

### 12.3 生效判据（怎么确认「真的热生效」）

```
[Nacos Config] Receive Nacos config change ...
Refresh keys changed: [rag.retrieval.vector.top-k, ...]
[RetrievalConfig] 配置热刷新生效（免重启）: hybrid=true, vectorTopK=30, ...
[RetrievalConfig] 参数变更明细: vector.top-k 20->30;
```

注意：`RetrievalSettings` 是 `RefreshScope`，**下一次真实检索请求**才会打印生效日志（懒刷新），发完配置后需要发一次问答或 `/api/health` 触发；不能只发配置就断定失败。

### 12.4 参数清单与默认值

15 个键见 `docs/docker-isolation.md` §14.2。常用四类：

- 召回量：`rag.retrieval.vector.top-k` / `rag.retrieval.bm25.top-k`（默认各 20）
- 融合：`fusion.strategy`（`rrf`/`weighted`）、`alpha` / `beta`、`rrf-k`
- 重排：`rerank.enabled`、`rerank.model`（`bge-m3`）、`rerank.top-n`（默认 5）、`rerank.max-candidates`
- 韧性：`rerank.breaker-threshold` / `breaker-cooldown-seconds`（默认 3 / 30s）、`fallback.vector-only`

### 12.5 Nacos 宕机兜底

`refresh-enabled: true` 已写入三份 `application.yml` 的 `spring.cloud.nacos.config` 段；但 Nacos 不可达时，`RetrievalSettings` 使用 `RetrievalProperties` 重绑定值（= yml 默认），检索链路照常工作，只是无法热更新。回退到「纯向量」只需 `rag.retrieval.hybrid.enabled=false`，与 Milvus 双模式互不影响。

### 12.6 回滚

```powershell
.\scripts\rag-retrieval-mode.ps1 -Mode reset    # 移除受管块，恢复 dataId 原始内容
.\scripts\rag-retrieval-mode.ps1 -Mode status   # 复核 15 参数生效值与来源
```

如需彻底回退代码：`git revert <P8 hash>` 后重新打包重启，Nacos 中残留的 `rag.retrieval.*` 键在无绑定类时被忽略，不影响启动。

---

## 13. P9 新增配置键：摄入去重与 BM25 持久化（2026-10-30）

### 13.1 四个键

| 键 | 默认 | 类型 | 生效方式 |
| --- | --- | --- | --- |
| rag.ingest.dedup.enabled | true | 开关 | 实时读取 Environment，下发后下一次上传即生效 |
| rag.ingest.dedup.force | false | 开关 | 同上（true = 重复文档强制重新摄入） |
| rag.ingest.dedup.chunk-similarity-threshold | 0.98 | 浮点（0.5–1.0） | 同上（切片近似折叠阈值） |
| rag.bm25.persist.enabled | true | 开关 | 同上（关 = 纯内存，P8 行为） |

对应 yml 段（gateway 与 rag 两份 application.yml 均已加入，agent 无需）：

~~~yaml
rag:
  ingest:
    dedup:
      enabled: ${RAG_INGEST_DEDUP_ENABLED:true}
      force: ${RAG_INGEST_DEDUP_FORCE:false}
      chunk-similarity-threshold: ${RAG_INGEST_DEDUP_CHUNK_SIM:0.98}
      dir: ${RAG_INGEST_DEDUP_DIR:data/ingest}
  bm25:
    persist:
      enabled: ${RAG_BM25_PERSIST_ENABLED:true}
      dir: ${RAG_BM25_PERSIST_DIR:data/bm25}
~~~

### 13.2 dataId 与作用范围

与 P8 相同：gateway 单进程只订阅 `rag-gateway.yaml`；分布式三进程部署时 rag-service 需同时下发 `rag-rag.yaml`，agent 侧无这些键。

### 13.3 下发与生效判据

~~~powershell
# 关闭去重（回退 P8 行为）
.\scripts\rag-retrieval-mode.ps1 -Mode dedup-off

# 关闭 BM25 持久化（回退纯内存）
.\scripts\rag-retrieval-mode.ps1 -Mode bm25-persist-off

# 查看生效值与来源
.\scripts\rag-retrieval-mode.ps1 -Mode status -UserToken $tok
~~~

判据（三条都要看）：

1. 日志出现 `Refresh keys changed: [rag.ingest.dedup.enabled]`（或对应键）；
2. `status` 中该键显示 `=false [Nacos(受管块)]`（来源列写明 Nacos）；
3. 行为证据：去重关闭后上传同一文档会新建 docId 且 Milvus 计数 +N、data/ 目录文件 mtime 不再变化。

> 注意：这两个开关**不是** @RefreshScope Bean，而是每次请求实时读 Environment，所以没有「懒重建」问题；但 Nacos 单机存在约 1s 读后写延迟，脚本已内置回读长度校验。

### 13.4 持久化文件位置

| 文件 | 内容 | 说明 |
| --- | --- | --- |
| data/ingest/doc-hashes.tsv | 去重登记册（#INGESTDEDUP） | 全量重写 + 原子替换 |
| data/bm25/bm25-index.tsv | BM25 快照（#BM25PERSIST，含 version） | 全量重写 + 原子替换 |

两目录已加入 .gitignore（运行期数据不进仓库）；容器化部署时若要跨重启保留，需把项目 data 目录挂成命名卷（当前单进程 gateway 直接落在工作目录，未容器化，故不涉及）。

### 13.5 回滚

~~~powershell
.\scripts\rag-retrieval-mode.ps1 -Mode dedup-off
.\scripts\rag-retrieval-mode.ps1 -Mode bm25-persist-off
.\scripts\rag-retrieval-mode.ps1 -Mode reset     # 复原 rag-gateway.yaml 原始 252 字节
~~~

或 `git revert <P9 hash>` 后重打包；旧代码不读 data/ 下两个文件，残留文件无副作用。

## 14. P10 桥接层参数热刷新（ai.bridge.*，2026-11-21）

### 14.1 键清单

gateway 单进程订阅 `rag-gateway.yaml`，以下 13 个键支持 Nacos 下发（`ai.bridge.demo.*` 供示例链使用）：

| 键 | 默认 | 热刷新行为 |
| --- | --- | --- |
| ai.bridge.enabled | true | 需重启（条件装配 `@ConditionalOnProperty` 在启动期求值） |
| ai.bridge.model.name | qwen3-4b:latest | 热生效（`@RefreshScope` 重建模型 Bean） |
| ai.bridge.model.base-url | http://localhost:11434/v1 | 热生效（重建） |
| ai.bridge.model.api-key | ollama | 热生效（重建） |
| ai.bridge.model.temperature | 0.2 | 热生效（重建） |
| ai.bridge.model.top-p | 0.9 | 热生效（重建） |
| ai.bridge.model.max-tokens | 512 | 热生效（重建） |
| ai.bridge.model.context-window | 4096 | 热生效（重建 + 下一次调用按新窗口裁剪） |
| ai.bridge.fallback.enabled | true | 实时生效（每次调用读属性） |
| ai.bridge.fallback.failure-threshold | 3 | 实时生效（下一次失败计数用新阈值） |
| ai.bridge.fallback.cooldown-seconds | 30 | 实时生效（下一次打开熔断用新冷却） |
| ai.bridge.exception.passthrough | true | 实时生效 |
| ai.bridge.demo.enabled | true | 需重启（条件装配） |

### 14.2 下发内容样例

```yaml
ai:
  bridge:
    model:
      temperature: 0.66
      max-tokens: 768
    fallback:
      enabled: true
      failure-threshold: 2
      cooldown-seconds: 20
```

与既有 `rag.meta` 段落同级追加即可（Nacos 单机有约 1s 读后写延迟，回读校验见 §13.3）。

### 14.3 生效判据（缺一不可）

1. 日志 `[Nacos Config] Receive Nacos config change: dataId=rag-gateway.yaml`；
2. 日志 `Refresh keys changed: [ai.bridge.model.temperature]`；
3. 日志 `[Bridge] 检测到配置变更 keys=[...] → 桥接层当前生效值：... temperature=0.66`；
4. **触发一次真实调用后**出现 `[SpringAiModel] (re)build OpenAiChatModel ... temperature=0.66`
   （`@RefreshScope` 懒重建，不触发会误判为失效）；
5. `GET /internal/bridge/status`（需带 `X-Internal-Token` 与登录后的 `X-Auth-Token`）
   `model.temperature` 已变为新值。

实测（2026-11-21）：0.2 → 0.66 于 3.0s 内生效并 rebuild；复原后 2.0s 内回到 0.2 并再次 rebuild，全程未重启。

### 14.4 运维命令（PowerShell）

```powershell
# 读取当前 AI 桥接生效参数
$h = @{ 'X-Internal-Token' = 'rag-internal-2026'; 'X-Auth-Token' = $tok; 'X-Device-Fingerprint' = 'ops-fp' }
Invoke-RestMethod http://127.0.0.1:18180/internal/bridge/status -Headers $h | ConvertTo-Json -Depth 5

# 发布温度变更（v1 配置接口，P9 脚本同样用法）
$body = @{
  dataId  = 'rag-gateway.yaml'
  group   = 'DEFAULT_GROUP'
  type    = 'yaml'
  content = (Get-Content .
ag-gateway.yaml -Raw) + "`nai:`n  bridge:`n    model:`n      temperature: 0.66`n"
}
Invoke-RestMethod -Method Post -Uri http://127.0.0.1:18848/nacos/v1/cs/configs -Body $body
```

### 14.5 回滚

- 运行时：把 `ai.bridge.enabled` 置 false 并**重启**（桥接 Bean 条件装配），或直接删除 `ai:` 段恢复默认；
- 配置回滚：`\scripts\rag-retrieval-mode.ps1 -Mode reset` 复原 `rag-gateway.yaml` 原始内容（会一并移除 ai.bridge 段）；
- 代码回滚：`git revert <P10 commit>` 后重打包，回到 P9 基线 53aa7f9。

## 15. P11 Agent 工具配置（ai.agent.toolkit.*，2026-11-21）

工具注册中心（`backend/agent-toolkit`）的配置全部走 Nacos，gateway 单进程订阅 `rag-gateway.yaml`。

### 15.1 键清单

| 键 | 默认 | 热刷新行为 |
| --- | --- | --- |
| ai.agent.toolkit.enabled | true | 热生效（`toolMap()` 每次现算；启动即 false 则跳过扫描，运行期改回 true 会补扫一次） |
| ai.agent.toolkit.scan-packages | com.rag | 需重启（启动期扫描） |
| ai.agent.toolkit.rate-limit.default-per-minute | 60 | 热生效（每次限流判定现读） |
| ai.agent.toolkit.rate-limit.per-user | true | 热生效 |
| ai.agent.toolkit.log.max-chars | 120 | 热生效 |
| ai.agent.toolkit.demo.enabled | true | 需重启（`@ConditionalOnProperty`） |
| ai.agent.toolkit.demo.max-tool-invocations | 4 | 热生效（下一轮 chat） |
| ai.agent.toolkit.demo.max-memory-messages | 10 | 热生效（新建会话记忆） |
| ai.agent.toolkit.tools.<name>.enabled | true | 热生效（下一轮 chat 即不可见） |
| ai.agent.toolkit.tools.<name>.rate-limit-per-minute | 未设置 | 热生效（覆盖注解值） |
| ai.agent.toolkit.tools.<name>.allowed-users | [] | 热生效（与注解白名单取并集） |
| ai.agent.toolkit.tools.<name>.redact-fields | [] | 热生效（日志整值掩码） |

`<name>` 即工具名（`@RagTool.name` 或 `@Tool` 值或方法名），当前内置示例：`queryDocument`、`daysBetween`。

### 15.2 下发内容样例

```yaml
ai:
  agent:
    toolkit:
      enabled: true
      rate-limit:
        per-minute: 60
        per-user: true
      tools:
        queryDocument:
          enabled: true
          rate-limit-per-minute: 30
          allowed-users: ["alice", "bob"]
          redact-fields: ["ownerId"]
        daysBetween:
          enabled: true
          rate-limit-per-minute: 2
```

### 15.3 生效判据（缺一不可）

1. 日志 `[Nacos Config] Receive Nacos config change: dataId=rag-gateway.yaml`；
2. 日志 `Refresh keys changed: [ai.agent.toolkit.tools.queryDocument.enabled]`；
3. `GET /internal/tool-agent/status`（`X-Internal-Token: rag-internal-2026` + 登录后的 `X-Auth-Token`）中 `toolkit.visible` / `toolkit.visibleTools` 已变化；
4. 实际 `POST /internal/tool-agent/invoke` 一次，返回/日志符合预期（限流覆盖值必须实际调用才可见，status 里 `rateLimitPerMinute` 是注解值）。

实测（2026-11-21）：单工具关闭 8s 内 `visible 2→1`；总开关关闭后 `enabled=false visible=0`；`daysBetween` 下发 rpm=2 后第 3 次调用返回 RATE_LIMITED；复原后 `visible=2`，`rag-gateway.yaml` 回到 252 字节。

### 15.4 运维命令（PowerShell）

```powershell
$h = @{ "X-Internal-Token" = "rag-internal-2026"; "X-Auth-Token" = $tok }
Invoke-RestMethod http://127.0.0.1:18180/internal/tool-agent/status -Headers $h | ConvertTo-Json -Depth 6

# 发布单工具开关
$body = @{
  dataId  = "rag-gateway.yaml"
  group   = "DEFAULT_GROUP"
  type    = "yaml"
  content = (Get-Content .\rag-gateway.yaml -Raw) + "`nai:`n  agent:`n    toolkit:`n      tools:`n        queryDocument:`n          enabled: false`n"
}
Invoke-RestMethod -Method Post -Uri http://127.0.0.1:18848/nacos/v1/cs/configs -Body $body
```

### 15.5 回滚

- 运行期：`ai.agent.toolkit.enabled: false`（即时，无需重启）→ Agent 退化为纯文本；
- 单工具：`ai.agent.toolkit.tools.<name>.enabled: false`；
- 配置回滚：`\scripts\rag-retrieval-mode.ps1 -Mode reset`（复原 `rag-gateway.yaml`，会移除 ai.agent.toolkit 段）；
- 代码回滚：`git revert <P11 commit>` → 回到 P10 基线 `1038ff3`。

---

## 16. P12 新增配置键：分布式限流与工具审计（2026-11-21）

P12 在 §15 的 `ai.agent.toolkit.*` 命名空间下新增 5 个键，全部 Nacos 可热刷新、全部有环境变量兜底。默认值即当前基线行为（分布式限流开、审计开、查询开），不改变任何存量语义。

### 16.1 配置项

| 键 | 默认 | 环境变量 | 作用 |
|---|---|---|---|
| `ai.agent.toolkit.rate-limit.distributed.enabled` | `true` | `AI_AGENT_TOOLKIT_RATELIMIT_DISTRIBUTED_ENABLED` | 分布式限流总开关。`false` = 强制回到 P11 单机滑动窗口（不碰 Redis） |
| `ai.agent.toolkit.rate-limit.distributed.key-prefix` | `agent:tool:ratelimit` | `AI_AGENT_TOOLKIT_RATELIMIT_KEY_PREFIX` | Redis ZSET key 前缀，完整结构 `{prefix}:{tool}:{user}` |
| `ai.agent.toolkit.audit.enabled` | `true` | `AI_AGENT_TOOLKIT_AUDIT_ENABLED` | 审计入库开关。`false` = 只累加 `skipped` 计数，不写库、不阻断调用 |
| `ai.agent.toolkit.audit.query-enabled` | `true` | `AI_AGENT_TOOLKIT_AUDIT_QUERY_ENABLED` | 审计查询接口开关。`false` = `GET /internal/tool-audit/list` 直接 503 |
| `ai.agent.toolkit.audit.max-page-size` | `100` | `AI_AGENT_TOOLKIT_AUDIT_MAX_PAGE_SIZE` | 查询分页上限（`size` 会被 clamp） |

与 §15 已有的 `ai.agent.toolkit.tools.<name>.rate-limit-per-minute` 联动：该键同时作用于分布式与单机两条限流路径，换实现不换语义。

### 16.2 Nacos 发布样例（dataId = rag-gateway.yaml）

```yaml
ai:
  agent:
    toolkit:
      rate-limit:
        distributed:
          enabled: true
          key-prefix: agent:tool:ratelimit
      audit:
        enabled: true
        query-enabled: true
        max-page-size: 100
      tools:
        daysBetween:
          rate-limit-per-minute: 3
```

> 只发布需要变更的键即可；Nacos 中的内容会**整体覆盖**本地同名配置，未写的键回落到 `application.yml` 默认值。

### 16.3 生效判据

1. 日志（gateway）：`Refresh keys changed: [ai.agent.toolkit.rate-limit.distributed.enabled]`；
2. `GET /internal/tool-audit/status` 的 `rateLimit.distributedEnabled` / `audit.enabled` / `audit.queryEnabled` 立即变化；
3. **限流实现是否切换必须实际调用一次再看 `rateLimit.mode`**：`redis` / `memory(disabled)` / `memory(no-redis)` / `memory(fallback)`（门面懒更新，不调用会看到上一次的旧 mode）；
4. 分布式计数是否真的没走 Redis：调用后 `docker exec rag-redis redis-cli -a ragredis2026 --no-auth-warning ZCARD agent:tool:ratelimit:daysBetween:alice` 应保持 `0`；
5. 审计开关：调用前后 `select count(*) from rag_agent.agent_tool_audit` 是否增长，以及 status 里 `submitted/saved/skipped/failed/dropped` 的增量。

实测（2026-11-21）：`distributed.enabled=false` 后 status `mode=memory(disabled)` 且 `ZCARD=0`；`audit.enabled=false` 后行数 10→10、`skipped=1`、工具仍返回 ok；`query-enabled=false` 后 `/list` 503；复原为 252 字节基线后 `/list` 200、`mode=redis`。

### 16.4 运维命令（PowerShell）

```powershell
$h = @{ "X-Internal-Token" = "rag-internal-2026"; "X-Auth-Token" = $tok }

# 状态聚合（audit + rateLimit）
Invoke-RestMethod http://127.0.0.1:18180/internal/tool-audit/status -Headers $h | ConvertTo-Json -Depth 6

# 审计分页查询（管理员可带 userId 过滤；普通用户会被强制本人）
Invoke-RestMethod "http://127.0.0.1:18180/internal/tool-audit/list?toolName=daysBetween&success=false&page=0&size=20" -Headers $h | ConvertTo-Json -Depth 6

# 关闭分布式限流（即时生效，免重启）
$body = @{
  dataId  = "rag-gateway.yaml"
  group   = "DEFAULT_GROUP"
  type    = "yaml"
  content = "ai:`n  agent:`n    toolkit:`n      rate-limit:`n        distributed:`n          enabled: false`n"
}
Invoke-RestMethod -Method Post -Uri http://127.0.0.1:18848/nacos/v1/cs/configs -Body $body
```

### 16.5 回滚

- 运行期（即时）：`ai.agent.toolkit.rate-limit.distributed.enabled=false` + `ai.agent.toolkit.audit.enabled=false` → 回到 P11 行为；
- 配置回滚：`\scripts\rag-retrieval-mode.ps1 -Mode reset`（复原 `rag-gateway.yaml`，会移除 ai.agent.toolkit 段）；
- 代码回滚：`git revert <P12 commit>` → 回到 P11 基线 `ada8342`；`agent_tool_audit` 表可保留；
- 详见 `docs/adr/ADR-05-agent-tool-audit-ratelimit.md` §11。

---

## 17. P13 会话持久化与记忆压缩配置（ai.agent.toolkit.session.*）

P13 新增 13 个键，全部由 Nacos 热刷新（`SessionProperties` 实时读 Environment，无需重启）。会话与消息落 MySQL（Flyway `V7__agent_session.sql`），消息体为 LangChain4j `ChatMessage` JSON。

### 17.1 键表

| 键 | 默认 | 说明 |
|---|---|---|
| `ai.agent.toolkit.session.enabled` | true | 持久化总开关；false → 会话接口 503，Agent 退回内存 `MessageWindowChatMemory` |
| `ai.agent.toolkit.session.auto-compress` | true | 自动压缩开关；false → 只截断 |
| `ai.agent.toolkit.session.ttl-seconds` | 604800 | 会话 TTL（滑动过期）；`<=0` 永不过期 |
| `ai.agent.toolkit.session.max-message-count` | 50 | 加载时有效消息上限（超出截断保留最近） |
| `ai.agent.toolkit.session.compress-threshold` | 3000 | 触发压缩的字符数阈值（clamp ≥200） |
| `ai.agent.toolkit.session.keep-recent-messages` | 6 | 压缩时保留最近条数（clamp ≥1） |
| `ai.agent.toolkit.session.summary-max-chars` | 800 | 摘要正文最大字符数 |
| `ai.agent.toolkit.session.compress-timeout-ms` | 8000 | 压缩超时熔断（0=同步无超时，仅测试/排障） |
| `ai.agent.toolkit.session.cleanup-enabled` | true | 定时 TTL 清理任务开关 |
| `ai.agent.toolkit.session.cleanup-fixed-delay-ms` | 60000 | 清理任务间隔（@Scheduled fixedDelay，改后需重启生效） |
| `ai.agent.toolkit.session.async-write` | true | 消息异步落库（复用 `approvalExecutor`） |
| `ai.agent.toolkit.session.max-page-size` | 100 | 分页上限（clamp ≥1） |
| `ai.agent.toolkit.session.chat-enabled` | true | `/internal/session/chat` 开关 |

环境变量兜底：`AI_AGENT_TOOLKIT_SESSION_ENABLED`、`…_AUTO_COMPRESS`、`…_TTL_SECONDS`、`…_MAX_MESSAGE_COUNT`、`…_COMPRESS_THRESHOLD`、`…_KEEP_RECENT`、`…_SUMMARY_MAX_CHARS`、`…_COMPRESS_TIMEOUT_MS`、`…_CLEANUP_ENABLED`、`…_ASYNC_WRITE`。

### 17.2 Nacos 样例（发布到 `rag-gateway.yaml`）

```yaml
ai:
  agent:
    toolkit:
      session:
        ttl-seconds: 3600
        compress-threshold: 2000
        keep-recent-messages: 4
        compress-timeout-ms: 3000
```

### 17.3 生效判据

- 日志：`[Nacos Config] Receive Nacos config change: dataId=rag-gateway.yaml` → `Refresh keys changed: [ai.agent.toolkit.session.…]`；
- 接口：`GET /internal/session/status` 返回当前生效值（`ttlSeconds`、`compressTimeoutMs`、`maxMessageCount`、`compressThreshold`、`keepRecentMessages`、`enabled` 等）；
- 实测（2026-11-21）：下发 `compress-timeout-ms=1000` + `max-message-count=4` 后 8s 内 status 变为 1000/4，压缩从 8s 超时降为 1s 降级，加载截断 6→4 条。

### 17.4 运维命令（PowerShell）

```powershell
$h = @{ "X-Internal-Token" = "rag-internal-2026"; "X-Auth-Token" = $tok; "X-Device-Fingerprint" = "ops-fp-001" }

# 查看会话配置与计数器
Invoke-RestMethod http://127.0.0.1:18180/internal/session/status -Headers $h | ConvertTo-Json -Depth 6

# 关闭持久化（即时生效，免重启）
$body = @{
  dataId  = "rag-gateway.yaml"; group = "DEFAULT_GROUP"; type = "yaml"
  content = "ai:`n  agent:`n    toolkit:`n      session:`n        enabled: false`n"
}
Invoke-RestMethod -Method Post -Uri http://127.0.0.1:18848/nacos/v1/cs/configs -Body $body

# 会话快照 / 分页消息
Invoke-RestMethod "http://127.0.0.1:18180/internal/session/1" -Headers $h
Invoke-RestMethod "http://127.0.0.1:18180/internal/session/1/messages?page=0&size=20" -Headers $h
```

### 17.5 回滚

- 运行期：`session.enabled=false`（会话接口 503，Agent 走内存记忆）+ `auto-compress=false`；
- 配置：`\scripts\rag-retrieval-mode.ps1 -Mode reset`（复原 `rag-gateway.yaml`）；
- 代码：`git revert <P13 commit>` → 回 P12 `4b5dca7`；两张会话表可保留；
- 详见 `docs/adr/ADR-06-agent-session-persistence.md` §12。

---

## 18. P14 桥接 URL 兼容、模型健康探针与统一 AI 异常码（2026-11-21）

P14 修复 P13 登记的遗留缺陷：`baseUrl` 自带 `/v1` 时 Spring AI 重复拼接导致 404。新增 5 个键全部 Nacos 热刷新（`probe.timeout-ms`、`probe.enabled`、`url-compat.enabled` 已实测免重启）。

### 18.1 键表

| 键 | 默认 | 说明 |
|---|---|---|
| `ai.bridge.url-compat.enabled` | true | URL 拼接兼容；false = 旧逻辑（baseUrl 原样 + 默认 `/v1/chat/completions`） |
| `ai.bridge.probe.enabled` | true | 模型健康探针 `GET /internal/bridge/health/model` 开关 |
| `ai.bridge.probe.timeout-ms` | 3000 | 探测超时（clamp 100–60000），每次探测读当前值 |
| `ai.bridge.probe.prompt` | ping | 探测 prompt |
| `ai.bridge.probe.max-echo-chars` | 120 | 探测回显最大字符 |

环境变量兜底：`AI_BRIDGE_URL_COMPAT_ENABLED`、`AI_BRIDGE_PROBE_ENABLED`、`AI_BRIDGE_PROBE_TIMEOUT_MS`。

> 注意：**Nacos 不能覆盖命令行参数**。若用 `--ai.bridge.model.base-url=...` 启动，改 baseUrl 必须重启；`probe.*` 与 `url-compat.enabled` 不受影响。

### 18.2 Nacos 样例（发布到 `rag-gateway.yaml`）

```yaml
ai:
  bridge:
    url-compat:
      enabled: true
    probe:
      enabled: true
      timeout-ms: 5000
```

### 18.3 生效判据

- 日志：`[Nacos Config] Receive Nacos config change: dataId=rag-gateway.yaml` → `Refresh keys changed: [ai.bridge.probe.timeout-ms]`；
- 模型重建日志（懒触发，需一次真实调用）：`[SpringAiModel] (re)build OpenAiChatModel baseUrl=... -> ... finalUrl=...`；
- 接口：`GET /internal/bridge/status` 的 `url{urlCompatEnabled, originalBaseUrl, resolvedBaseUrl, completionsPath, finalUrl, v1Stripped, note}` 与 `probe{enabled, timeoutMs, endpoint}`；
- 实测（2026-11-21）：`timeout-ms` 1500→60000 后，同一 5s 慢模型探针由 `down code=6101` 变 `up latency=5029ms`；`url-compat.enabled=false` 后 `finalUrl` 变 `/v1/v1/chat/completions`、探针 `down code=6103`，改回 true 后 19ms 恢复。

### 18.4 运维命令（PowerShell）

```powershell
$h = @{ "X-Internal-Token" = "rag-internal-2026"; "X-Auth-Token" = $tok; "X-Device-Fingerprint" = "ops-fp-001" }

# 桥接状态（URL 归一 + 探针配置 + 异常码数量）
Invoke-RestMethod http://127.0.0.1:18180/internal/bridge/status -Headers $h | ConvertTo-Json -Depth 6

# 模型健康探针（up→200 / down→503 / 关闭→200 code=6202）
Invoke-RestMethod "http://127.0.0.1:18180/internal/bridge/health/model?timeoutMs=5000" -Headers $h

# 统一异常码表（21 个）与按 type 反查
Invoke-RestMethod "http://127.0.0.1:18180/internal/bridge/error-codes" -Headers $h
Invoke-RestMethod "http://127.0.0.1:18180/internal/bridge/error-codes?type=FORBIDDEN" -Headers $h

# 下发（示例：探测超时 5s）
$body = @{
  dataId  = "rag-gateway.yaml"; group = "DEFAULT_GROUP"; type = "yaml"
  content = "ai:`n  bridge:`n    probe:`n      timeout-ms: 5000`n"
}
Invoke-RestMethod -Method Post -Uri http://127.0.0.1:18848/nacos/v1/cs/configs -Body $body
```

### 18.5 回滚

- 运行期：`url-compat.enabled=false`（回旧拼接，复现 404 用于对照）、`probe.enabled=false`（停止探测与告警）；
- 配置：`\scripts\rag-retrieval-mode.ps1 -Mode reset` 复原 `rag-gateway.yaml`；
- 代码：`git revert <P14 commit>` → 回 P13 `46d5af7`；
- 详见 `docs/adr/ADR-07-bridge-url-fix-and-error-code.md` §8。

---

## 19. P15 流式输出标准化配置（ai.agent.stream.*，2026-11-21）

P15 为标准 SSE 链路（`GET /internal/agent/stream/chat`）新增 6 个键，全部 Nacos 热刷新；旧 `/api/chat/stream` 完全不受影响。

### 19.1 键表

| 键 | 默认 | 说明 |
|---|---|---|
| `ai.agent.stream.enabled` | true | 标准化 SSE 总开关；false 时新接口立即返回单个 error 事件（code 6501）并提示回退 `/api/chat/stream`（运行期判定，免重启） |
| `ai.agent.stream.chunk-size` | 24 | 节流目标分片字符数（≥1，clamp） |
| `ai.agent.stream.min-interval-ms` | 40 | 最小 flush 间隔毫秒（0 表示每片立即发） |
| `ai.agent.stream.throttle-enabled` | true | 关闭 → 原样透传，不做合并 |
| `ai.agent.stream.sse-timeout-seconds` | 120 | SseEmitter 超时（clamp 5–3600） |
| `ai.agent.stream.tool-events-enabled` | true | 是否推送 `tool_call` / `tool_result` 事件 |

环境变量兜底：`AI_AGENT_STREAM_ENABLED`、`AI_AGENT_STREAM_CHUNK_SIZE`、`AI_AGENT_STREAM_MIN_INTERVAL_MS`、`AI_AGENT_STREAM_THROTTLE_ENABLED`、`AI_AGENT_STREAM_SSE_TIMEOUT_SECONDS`、`AI_AGENT_STREAM_TOOL_EVENTS_ENABLED`。

> 注意：`@ConditionalOnProperty` 只在启动生效，P15 把总开关判定写在 Controller/Service 运行期，因此 `enabled=false` 可以热生效；但若关闭状态下重启，adapter Bean 不会装配，status 显示 `adapter.available=false`。

### 19.2 Nacos 样例（发布到 `rag-gateway.yaml`）

```yaml
rag:
  meta:
    config-source: rag-nacos-container
ai:
  agent:
    stream:
      enabled: true
      chunk-size: 8
      min-interval-ms: 20
      throttle-enabled: true
      sse-timeout-seconds: 120
      tool-events-enabled: true
```

> 坑：该文件若已有 `ai:` 顶层节点（例如 P14 的 `ai.bridge`），**必须合并进同一个 `ai:` 节点**。重复顶层键会被 Spring 的 YAML 解析静默丢弃，表现为配置「发布了但不生效」。

### 19.3 生效判据

1. 日志：`Refresh keys changed: [ai.agent.stream.chunk-size, ai.agent.stream.min-interval-ms]`（gateway）；
2. 接口：`GET /internal/agent/stream/status` 的 `adapter{enabled,throttleEnabled,chunkSize,minIntervalMs,sseTimeoutSeconds,toolEventsEnabled,streams,completed,interrupted,failed,chunks}`；
3. 下一条流的 `meta` 事件里 `throttle{enabled,chunkSize,minIntervalMs}` 即为新值，无需重启；
4. 关总开关：`/chat` 立刻返回 `event:error data.code=6501`，message 提示回退旧接口；
5. 审计：`GET /internal/tool-audit/status` → `audit.stream{started,completed,interrupted,failed}`；明细 `GET /internal/tool-audit/list?toolName=agent-stream`。

实测（2026-11-21）：chunk-size 5 / min-interval 1000 → chunk 长度 5,5,5,1；改回 8/20 → 2,8,6；`enabled=false` → 6501；`enabled=true` → 同一 pid 恢复 `meta,chunk,chunk,completion`。

### 19.4 运维命令（PowerShell）

```powershell
$h = @{ "X-Internal-Token" = "rag-internal-2026"; "X-Auth-Token" = $tok; "X-Device-Fingerprint" = "ops-fp-001" }

# 流式适配器与审计状态
Invoke-RestMethod http://127.0.0.1:18180/internal/agent/stream/status -Headers $h | ConvertTo-Json -Depth 6

# 流式对话（SSE，需 sessionId；curl.exe -N 便于观察逐帧）
curl.exe -N "http://127.0.0.1:18180/internal/agent/stream/chat?sessionId=21&query=你好" `
  -H "X-Internal-Token: rag-internal-2026" -H "X-Auth-Token: $tok" -H "X-Device-Fingerprint: ops-fp-001"

# 关闭标准化 SSE（即时，免重启）
$body = @{
  dataId  = "rag-gateway.yaml"; group = "DEFAULT_GROUP"; type = "yaml"
  content = "ai:`n  agent:`n    stream:`n      enabled: false`n"
}
Invoke-RestMethod -Method Post -Uri http://127.0.0.1:18848/nacos/v1/cs/configs -Body $body
```

### 19.5 回滚

- 运行期（即时）：`ai.agent.stream.enabled=false` → 前端回退 `/api/chat/stream`（旧 step/delta/done 协议不变）；
- 配置：`\scripts\rag-retrieval-mode.ps1 -Mode reset` 复原 `rag-gateway.yaml` 252 字节基线；
- 代码：`git revert <P15 commit>` → 回 P14 `4783cff`（无表结构变更，无 Flyway 清理）；
- 详见 `docs/adr/ADR-08-sse-stream-standard.md` §10。

## 20. P16 新旧流双路由灰度与调试面板配置（2026-11-22）

P16 在 P15 标准流之上加「灰度 + 观测」两类配置：**路由开关**决定旧 `/api/chat/stream` 是否放行，**调试开关**决定 `/internal/stream-debug/**` 是否可用。共 6 键，全部 Nacos 热刷新；P15 的 6 个 `ai.agent.stream.*` 键语义不变。

### 20.1 键表

| 键 | 默认 | 说明 |
|---|---|---|
| `ai.agent.stream.legacy-route.enabled` | true | 旧流式接口总开关。false → `GET /api/chat/stream` 立即 503 + code 6501（body.data.fallback 指向新流），新流不受影响 |
| `ai.agent.stream.legacy-route.fallback-message` | 旧流式接口已关闭，请改用 /internal/agent/stream/chat | 503 响应 message 文案 |
| `ai.agent.stream.debug.enabled` | true | 调试记录与面板总开关。false → 不录制，`/internal/stream-debug/{status,list,detail,clear}` 一律 403 code 6501 |
| `ai.agent.stream.debug.max-entries` | 200 | 内存保留 trace 条数（clamp 10–2000），超出淘汰最旧 |
| `ai.agent.stream.debug.list-limit` | 50 | 列表默认返回条数（clamp 1–200） |
| `ai.agent.stream.stress.max-concurrency` | 8 | 压测脚本读取的默认并发上限（clamp 1–64），服务端不做强制 |

环境变量兜底：`AI_AGENT_STREAM_LEGACY_ROUTE_ENABLED`、`AI_AGENT_STREAM_LEGACY_FALLBACK_MESSAGE`、`AI_AGENT_STREAM_DEBUG_ENABLED`、`AI_AGENT_STREAM_DEBUG_MAX_ENTRIES`、`AI_AGENT_STREAM_DEBUG_LIST_LIMIT`、`AI_AGENT_STREAM_STRESS_MAX_CONCURRENCY`（由 `StreamEnvironmentPostProcessor` 注入，order=HIGHEST_PRECEDENCE+26）。

> 启动日志锚点：`[StreamRouteMode] legacyRoute=true debug=true maxEntries=200 listLimit=50 stressMaxConcurrency=8`。

### 20.2 Nacos 样例（发布到 `rag-gateway.yaml`）

```yaml
rag:
  meta:
    config-source: rag-nacos-container
ai:
  agent:
    stream:
      legacy-route:
        enabled: true          # 灰度：false 关闭旧 /api/chat/stream
      debug:
        enabled: true          # false 关闭 /internal/stream-debug/**（403）
        max-entries: 200
        list-limit: 50
      stress:
        max-concurrency: 8
```

> 注意：若文件里已有 `ai:` 顶层节点（P14 `ai.bridge`、P15 `ai.agent.stream`），**必须合并进同一个 `ai:`**；重复顶层键会被 Spring YAML 静默丢弃（P15 踩过）。

### 20.3 生效判据

1. 日志：`Refresh keys changed: [ai.agent.stream.legacy-route.enabled]`（gateway）；
2. 路由：关闭后 `curl -i http://127.0.0.1:18180/api/chat/stream?...` → `HTTP/1.1 503` + `{"code":6501,...,"fallback":"/internal/agent/stream/chat"}`；恢复 true → `200 text/event-stream`；
3. 面板：`GET /internal/stream-debug/status` 的 `legacyRouteEnabled/debugEnabled/maxEntries/listLimit/stressMaxConcurrency` 即新值；
4. 面板关闭：三个读端点 + clear 全部 `403 {"code":6501,"message":"流式调试面板已关闭（ai.agent.stream.debug.enabled=false）"}`；
5. 实测（2026-11-22）：`legacy-route` 关闭后 2–3s 生效（503），恢复 true 后同一 pid 回 200；`debug.enabled=false` 后 403，恢复后 200；`stress.max-concurrency=3` 在 `/status` 即时可见。

### 20.4 运维命令（PowerShell）

```powershell
$tok = (Invoke-RestMethod -Method Post -Uri http://127.0.0.1:18180/api/auth/login `
  -ContentType "application/json" -Headers @{ "X-Device-Fingerprint" = "ops-fp-001" } `
  -Body (@{ userId = "alice"; password = "rag123456" } | ConvertTo-Json)).data.token

$h = @{ "X-Internal-Token" = "rag-internal-2026"; "X-Auth-Token" = $tok; "X-Device-Fingerprint" = "ops-fp-001" }

# 灰度状态（含 legacyRouteEnabled / debugEnabled / 丢弃计数）
Invoke-RestMethod http://127.0.0.1:18180/internal/stream-debug/status -Headers $h | ConvertTo-Json -Depth 6

# 按会话看最近 10 条流
Invoke-RestMethod "http://127.0.0.1:18180/internal/stream-debug/list?sessionId=25&limit=10" -Headers $h | ConvertTo-Json -Depth 8

# 按 traceId 复盘事件序列 + 审计状态
Invoke-RestMethod "http://127.0.0.1:18180/internal/stream-debug/detail/sse-1a2019b284b" -Headers $h | ConvertTo-Json -Depth 10

# 关闭旧流（灰度切新流），免重启
$body = @{ dataId = "rag-gateway.yaml"; group = "DEFAULT_GROUP"; type = "yaml"
  content = "ai:`n  agent:`n    stream:`n      legacy-route:`n        enabled: false`n" }
Invoke-RestMethod -Method Post -Uri http://127.0.0.1:18848/nacos/v1/cs/configs -Body $body

# 一键压测（并发 + 断连 + 热切换 + 复原）
pwsh -File .\scripts\stream-stress-test.ps1 -Mode all -Concurrency 3
```

### 20.5 回滚

- 运行期（即时）：`ai.agent.stream.legacy-route.enabled=true` 恢复旧流；`ai.agent.stream.debug.enabled=false` 关面板；
- 配置：`\scripts\rag-retrieval-mode.ps1 -Mode reset`（移除受管块，`rag-gateway.yaml` 回 252 字节基线）；
- 代码：`git revert <P16 commit>` → 回 P15 `8705307`（无 Flyway / 表结构变更）；
- 详见 `docs/adr/ADR-09-stream-legacy-compat.md` §10。

## 21. P17 知识库异步导入流水线配置（ai.kb.import.*，2026-11-22）

P17 把"上传即同步向量化"改为"同步受理 + RabbitMQ 异步流水线"，12 个键全部 Nacos 热刷新（免重启）。实现与设计详见 `docs/adr/ADR-10-kb-async-import-pipeline.md`。

### 21.1 配置键

| 键 | 默认 | 热刷新 | 说明 |
|---|---|---|---|
| `ai.kb.import.enabled` | true | ✅ | 导入总开关；false 时 `POST /api/kb/import/upload` 与 `/retry/{id}` 返回 503，查询接口仍可用 |
| `ai.kb.import.mq-enabled` | true | ⚠️ 需重启 | false 时同步执行（无重试/无死信）；MQ 拓扑 Bean 由 `@ConditionalOnProperty` 决定，**改它要重启** |
| `ai.kb.import.listener-auto-startup` | true | ⚠️ 需重启 | 消费者自启开关；false 时消息积压在 `rag.kb.import.queue` |
| `ai.kb.import.allowed-extensions` | pdf,md,docx,txt | ✅ | 扩展名白名单（大小写不敏感）；非法格式直接 FAILED，**不入队** |
| `ai.kb.import.max-file-size-bytes` | 52428800 | ✅ | 单文件上限；生效值下限 clamp 1024 |
| `ai.kb.import.max-batch-count` | 10 | ✅ | 单次批量上传文件数上限 |
| `ai.kb.import.max-concurrent-tasks` | 4 | ✅ | 活跃任务（PENDING/UPLOADED/PARSING/CHUNKING/EMBEDDING）上限 |
| `ai.kb.import.max-retry` | 3 | ✅ | 最大尝试次数（含首次）；默认最多 2 次重试 |
| `ai.kb.import.retry-backoff-ms` | 3000 | ✅ | 首次退避；之后指数翻倍（3000→6000→12000…） |
| `ai.kb.import.max-backoff-ms` | 60000 | ✅ | 退避上限 |
| `ai.kb.import.dead-letter-enabled` | true | ✅ | false 时重试耗尽直接 FAILED，不进死信队列 |
| `ai.kb.import.max-page-size` | 100 | ✅ | 任务查询分页 size 上限 |

环境变量前缀 `AI_KB_IMPORT_*`（如 `AI_KB_IMPORT_ENABLED=false`、`AI_KB_IMPORT_ALLOWED_EXTENSIONS=pdf,docx`），由 `ImportEnvironmentPostProcessor` 注入，优先级高于 Nacos 与 yml。

### 21.2 Nacos 配置样例

```yaml
ai:
  kb:
    import:
      enabled: true
      mq-enabled: true
      allowed-extensions: pdf,md,docx,txt
      max-file-size-bytes: 52428800
      max-batch-count: 10
      max-concurrent-tasks: 4
      max-retry: 3
      retry-backoff-ms: 3000
      max-backoff-ms: 60000
      dead-letter-enabled: true
      max-page-size: 100
```

> dataId 用 `rag-gateway.yaml`（gateway 单进程只订阅这一份）；分布式 rag-service 用 `rag-rag.yaml`。
> **注意**：Nacos YAML 顶层 key 重复会被静默丢弃，下发时必须合并进同一棵 `ai:`，不能追加第二个 `ai:`。

### 21.3 判据

1. 热刷新日志：`Refresh keys changed: [ai.kb.import.allowed-extensions]`（Nacos 长轮询，1–3s）；
2. 状态接口：`GET /api/kb/import/status` → `data.enabled / allowedExtensions / maxFileSizeBytes / maxConcurrentTasks / maxRetry / retryBackoffMs / deadLetterEnabled / activeTasks / totalTasks`，字段值即时反映 Nacos；
3. 行为判据（实测 2026-11-22，pid 全程未变）：
   - 白名单改 `pdf,md,docx` → `.txt` 上传立即 `FAILED / FILE_TYPE_NOT_ALLOWED`「文件类型不允许：txt（白名单 [pdf, md, docx]）」；
   - `max-file-size-bytes=200` → 生效值 clamp 1024 → 3861B 文件 `FILE_TOO_LARGE`「文件超过上限 1024 字节（实际 3861）」；
   - `max-batch-count=1` → 传 2 个文件 `1001`「单次批量上传最多 1 个文件，本次 2」；
   - `dead-letter-enabled=false` + 停 Ollama → 直接 `FAILED`、`retryCount=0`；
   - `max-concurrent-tasks=1` → 第二单 `1001`「并发导入任务已达上限 1，请稍后重试」，`status.activeTasks=1`；
   - `retry-backoff-ms` 改动即时体现在重试投递的 TTL（每条消息自带 `expiration`）。

### 21.4 运维命令（PowerShell）

```powershell
$tok = (Invoke-RestMethod -Method Post -Uri http://127.0.0.1:18180/api/auth/login `
  -ContentType "application/json" -Headers @{ "X-Device-Fingerprint" = "ops-fp-001" } `
  -Body (@{ userId = "alice"; password = "rag123456" } | ConvertTo-Json)).data.token
$h = @{ "X-Auth-Token" = $tok; "X-Device-Fingerprint" = "ops-fp-001" }

# 流水线状态
Invoke-RestMethod http://127.0.0.1:18180/api/kb/import/status -Headers $h | ConvertTo-Json -Depth 6

# 上传（kbId 省略则落到个人空间 kb-{user}）
curl.exe -s -X POST http://127.0.0.1:18180/api/kb/import/upload -H "X-Auth-Token: $tok" `
  -H "X-Device-Fingerprint: ops-fp-001" -F "files=@D:docs员工手册.txt" -F "kbId=kb-alice" -F "title=员工手册"

# 任务列表 / 详情 / 重推死信（admin 可看全量，普通用户只看自己）
Invoke-RestMethod "http://127.0.0.1:18180/api/kb/import/tasks?status=DEAD&page=0&size=20" -Headers $h | ConvertTo-Json -Depth 6
Invoke-RestMethod http://127.0.0.1:18180/api/kb/import/tasks/4 -Headers $h | ConvertTo-Json -Depth 6
Invoke-RestMethod -Method Post http://127.0.0.1:18180/api/kb/import/retry/4 -Headers $h | ConvertTo-Json -Depth 6

# MQ 队列积压（容器内 AMQP 5672）
docker exec rag-rabbitmq rabbitmqctl list_queues name messages | Select-String "rag.kb.import"

# 审计（tool_name=kb-import，10 类事件）
docker exec rag-mysql mysql -uroot -proot123456 -D rag --default-character-set=utf8mb4 -e `
 "SELECT error_type, COUNT(*) FROM agent_tool_audit WHERE tool_name='kb-import' GROUP BY error_type;"
```

### 21.5 回滚

- 运行期（即时，免重启）：`ai.kb.import.enabled=false`（入口 503）；`ai.kb.import.dead-letter-enabled=false`（耗尽直接 FAILED）；`listener-auto-startup=false`（停止消费，任务留队列）；
- 配置复原：`scripts/rag-retrieval-mode.ps1 -Mode reset`，或 P17 受管块脚本 reset（`rag-gateway.yaml` 回 252 字节基线）；
- 队列清理（按需）：`docker exec rag-rabbitmq rabbitmqctl purge_queue rag.kb.import.queue`（同样对 `rag.kb.import.retry.queue` / `rag.kb.import.dlq`）；
- 代码：`git revert <P17 commit>` → 回 P16 基线 `12a4eee`（`backend/rag-kb` 为纯新增模块，V8 表可保留，不影响其他业务表）；
- 详见 `docs/adr/ADR-10-kb-async-import-pipeline.md` §12。

## 22. P18 回收站 / 版本快照配置（`ai.kb.recycle.*`，9 键，全部热刷新）

> 作用域：`backend/rag-kb` 的 `KbDocRecycleService`、`KbDocSnapshotService`、`KbRecycleCleanJob`。
> 对应接口：`/api/kb/recycle/**`、`/api/kb/docs/{docId}/snapshots`、`/api/kb/docs/{docId}/overwrite`。
> 详细设计见 `docs/adr/ADR-11-kb-recycle-snapshot.md`。

### 22.1 配置键表

| 键 | 默认 | 取值范围 / 约束 | 热刷新 | 说明 |
|---|---|---|---|---|
| `ai.kb.recycle.enabled` | true | bool | ✅ | 回收站总开关；false 时写接口 503（code 9999），只读列表保留 |
| `ai.kb.recycle.snapshot-enabled` | true | bool | ✅ | 版本快照子开关；false 时 `capture` 直接返回 null（覆盖上传不产快照） |
| `ai.kb.recycle.ttl-seconds` | 604800 | ≥60（clamp） | ✅ | 回收站保留时长，调度按 `deleted_at < now - ttl` 取到期文档 |
| `ai.kb.recycle.clean-enabled` | true | bool | ✅ | TTL 自动清理开关；false 时调度直接返回 0，不查库 |
| `ai.kb.recycle.clean-fixed-delay-ms` | 60000 | ≥5000 | ✅ | `fixedDelay`，改后由 Nacos 刷新到 `@Scheduled` 占位符外的 status 展示；实际调度周期以启动时占位符为准，重启后完全生效 |
| `ai.kb.recycle.clean-initial-delay-ms` | 30000 | ≥1000 | ⚠️ 重启生效 | `initialDelay`，仅在启动时读取 |
| `ai.kb.recycle.max-batch` | 50 | 1–500（clamp） | ✅ | 单轮硬删上限，同时作为回收站列表 `size` 上限 |
| `ai.kb.recycle.max-snapshots` | 5 | 1–50（clamp） | ✅ | 单文档快照保留数，超限删最旧（对象 + 行） |
| `ai.kb.recycle.lock-ttl-seconds` | 300 | ≥30 | ✅ | 清理锁 `rag:lock:kb:recycle:clean` 的 TTL |

环境变量同名映射（`RecycleEnvironmentPostProcessor`，order = `HIGHEST_PRECEDENCE + 30`）：

```text
AI_KB_RECYCLE_ENABLED / AI_KB_RECYCLE_SNAPSHOT_ENABLED / AI_KB_RECYCLE_TTL_SECONDS
AI_KB_RECYCLE_CLEAN_ENABLED / AI_KB_RECYCLE_CLEAN_FIXED_DELAY_MS / AI_KB_RECYCLE_CLEAN_INITIAL_DELAY_MS
AI_KB_RECYCLE_MAX_BATCH / AI_KB_RECYCLE_MAX_SNAPSHOTS / AI_KB_RECYCLE_LOCK_TTL_SECONDS
```

优先级：**env > Nacos / application.yml > 内置默认值**（默认值以 `addLast` 兜底，不会压住 Nacos）。

### 22.2 Nacos 配置样例（`rag-gateway.yaml`）

```yaml
ai:
  kb:
    recycle:
      enabled: true
      snapshot-enabled: true
      ttl-seconds: 604800
      clean-enabled: true
      clean-fixed-delay-ms: 60000
      clean-initial-delay-ms: 30000
      max-batch: 50
      max-snapshots: 5
      lock-ttl-seconds: 300
```

> 注意 YAML **不要出现重复顶层 `ai:`**，否则 Nacos 客户端解析时后段会被静默丢弃。网关单进程只 import `rag-gateway.yaml`，分布式 rag-service 独立进程才读 `rag-rag.yaml`。

### 22.3 生效判据

| 动作 | 判据 |
|---|---|
| 改任意键 | 日志 `[Nacos Config] Receive Nacos config change` + `Refresh keys changed: [ai.kb.recycle.*]`，随后 `GET /api/kb/recycle/status` 立即反映新值（无需重启） |
| `enabled=false` | `POST /api/kb/recycle/{docId}` 返回 503 `{"code":9999,"message":"回收站功能已关闭（ai.kb.recycle.enabled=false）"}`；`/status` 中 `enabled=false` |
| `clean-enabled=false` | 调度不再硬删；日志无 `[KbRecycleJob] 清理完成`；到期文档在回收站内保留（`deleted_at` 不变） |
| TTL 真清理 | 日志三连：`[DualIndexCleaner] Milvus 向量清理成功 docId=N` → `BM25 索引清理成功 docId=N` → `[KbRecycle] TTL 清理一轮完成 到期=x 成功=y`，随后 `[KbRecycleJob] 清理完成 硬删=y 索引修复=z` |
| 索引失败 | `documents.clean_state=CLEAN_FAILED` + `clean_error` 记原因；审计 `CLEAN_FAILED`；文档仍在回收站 |
| 快照上限 | 覆盖上传后 `GET /api/kb/docs/{docId}/snapshots` 条数 ≤ `max-snapshots`（超出删最旧） |

### 22.4 运维命令（PowerShell）

```powershell
$tok = (Invoke-RestMethod -Method Post -Uri http://127.0.0.1:18180/api/auth/login `
  -ContentType "application/json" -Headers @{ "X-Device-Fingerprint" = "ops-fp-001" } `
  -Body (@{ userId = "alice"; password = "rag123456" } | ConvertTo-Json)).data.token
$h = @{ "X-Auth-Token" = $tok; "X-Device-Fingerprint" = "ops-fp-001" }

# 回收站状态（9 键生效值 + 计数）
Invoke-RestMethod http://127.0.0.1:18180/api/kb/recycle/status -Headers $h | ConvertTo-Json -Depth 5

# 回收站列表（按知识库空间隔离；ADMIN 可看全量）
Invoke-RestMethod "http://127.0.0.1:18180/api/kb/recycle?kbId=kb-alice&page=0&size=20" -Headers $h | ConvertTo-Json -Depth 5

# 软删 / 恢复 / 硬删 / 清理重试
Invoke-RestMethod -Method Post "http://127.0.0.1:18180/api/kb/recycle/174?kbId=kb-alice" -Headers $h | ConvertTo-Json -Depth 5
Invoke-RestMethod -Method Post "http://127.0.0.1:18180/api/kb/recycle/174/restore?kbId=kb-alice" -Headers $h | ConvertTo-Json -Depth 5
Invoke-RestMethod -Method Delete "http://127.0.0.1:18180/api/kb/recycle/174?kbId=kb-alice" -Headers $h | ConvertTo-Json -Depth 5
Invoke-RestMethod -Method Post "http://127.0.0.1:18180/api/kb/recycle/174/clean-retry?kbId=kb-alice" -Headers $h | ConvertTo-Json -Depth 5

# 版本快照 / 覆盖上传 / 回滚
Invoke-RestMethod "http://127.0.0.1:18180/api/kb/docs/174/snapshots" -Headers $h | ConvertTo-Json -Depth 5
curl.exe -s -X POST "http://127.0.0.1:18180/api/kb/docs/174/overwrite?kbId=kb-alice" -H "X-Auth-Token: $tok" `
  -H "X-Device-Fingerprint: ops-fp-001" -F "file=@D:\docs\员工手册-v2.txt"
Invoke-RestMethod -Method Post "http://127.0.0.1:18180/api/kb/docs/174/snapshots/1/rollback?kbId=kb-alice" -Headers $h | ConvertTo-Json -Depth 5

# 审计（tool_name=kb-recycle，8 类事件）
docker exec rag-mysql mysql -uroot -prag_root_2026 -D rag_agent --default-character-set=utf8mb4 -e `
 "SELECT error_type, COUNT(*) FROM agent_tool_audit WHERE tool_name='kb-recycle' GROUP BY error_type;"
docker exec rag-mysql mysql -uroot -prag_root_2026 -D rag_agent --default-character-set=utf8mb4 -e `
 "SELECT id, trace_id, user_id, error_type, input_summary, create_time FROM agent_tool_audit WHERE tool_name='kb-recycle' ORDER BY id DESC LIMIT 10;"

# 回收站计数 / 清理失败残留
docker exec rag-mysql mysql -uroot -prag_root_2026 -D rag_agent -e `
 "SELECT clean_state, COUNT(*) FROM documents WHERE deleted_at IS NOT NULL GROUP BY clean_state;"
```

### 22.5 回滚

- **运行期即时**：`ai.kb.recycle.enabled=false`（写接口 503）+ `ai.kb.recycle.clean-enabled=false`（停止自动清理），无需重启；
- **配置复原**：`scripts/rag-retrieval-mode.ps1 -Mode reset`，或 P18 受管块 reset（`rag-gateway.yaml` 回 252 字节基线，sha1 `e7b743cd35e3`）；
- **代码回滚**：`git revert <P18 commit>` → 回 P17 基线 `44909cc`；V9 表与 `documents` 新增列可保留（`clean_state` 有默认值 `CLEAN`，旧代码不受影响）；
- **索引补偿**：已硬删文档用快照对象重推 P17 导入任务（`kb_doc_snapshot.object_name`）即可恢复向量；
- 详见 `docs/adr/ADR-11-kb-recycle-snapshot.md` §13。

---

## 23. P19 知识库空间 RBAC 与配额（12 键）

> 适用：`KbSpaceProperties`（前缀 `ai.kb.space`）。配置优先级：环境变量 `AI_KB_SPACE_*`（addFirst 强制覆盖）> Nacos `rag-gateway.yaml` / `application.yml` > `KbSpaceEnvironmentPostProcessor` 内置默认值（addLast）。
> 生效方式：`@ConfigurationProperties` 重绑定 + 运行期判定，除 `enabled` 的 503 判定外**全部免重启**。

### 23.1 键表

| 键 | 默认 | 热生效 | 说明 |
|---|---|---|---|
| `ai.kb.space.enabled` | `true` | ✅ | 空间模块总开关；`false` → `/api/kb/spaces/**` 全部 503（`code=9999`，message「空间模块已关闭（ai.kb.space.enabled=false）」） |
| `ai.kb.space.rbac-enabled` | `true` | ✅ | `false` → 回退 P17/P18 旧单 owner 鉴权（`KbSpaceGuard`：owner 或平台 ADMIN） |
| `ai.kb.space.quota-enabled` | `true` | ✅ | `false` → 上传/恢复不做配额校验（既有文档与切片不删除） |
| `ai.kb.space.audit-enabled` | `true` | ✅ | `false` → 不再写 `tool_name=kb-space` 审计 |
| `ai.kb.space.default-max-documents` | `1000` | ✅ | 空间默认文档数上限（0=不限；空间无 `kb_space_quota` 行时生效） |
| `ai.kb.space.default-max-chunks` | `100000` | ✅ | 默认分片数上限（0=不限） |
| `ai.kb.space.default-max-storage-bytes` | `1073741824` | ✅ | 默认存储上限 1 GiB（0=不限） |
| `ai.kb.space.allow-queue-when-exceeded` | `false` | ✅ | `true` → 超限只记 `QUOTA_EXCEEDED` 审计并放行；`false` → 抛 `code=2011` |
| `ai.kb.space.read-allowed-when-disabled` | `true` | ✅ | 停用/灰度禁用空间是否仍允许**读**；`false` → 读也 403「只读检索已关闭」 |
| `ai.kb.space.allow-platform-admin` | `true` | ✅ | 平台管理员（`users.role=ADMIN`）是否旁路为空间 ADMIN |
| `ai.kb.space.disabled-spaces` | `[]` | ✅ | 灰度禁用空间 ID 列表（大小写不敏感、自动 trim）；只由 Nacos/yml 提供，不在 EPP 默认值内 |
| `ai.kb.space.max-page-size` | `100` | ✅ | 成员/空间分页上限，读取时 clamp 到 1–500 |

### 23.2 发布样例（必须从 252 字节基线整块替换，不可追加第二段 `ai:`）

```yaml
rag:
  meta:
    config-source: rag-nacos-container
    published-at: "2026-10-20"
ai:
  kb:
    space:
      enabled: true
      rbac-enabled: true
      quota-enabled: true
      audit-enabled: true
      default-max-documents: 1000
      default-max-chunks: 100000
      default-max-storage-bytes: 1073741824
      allow-queue-when-exceeded: false
      read-allowed-when-disabled: true
      allow-platform-admin: true
      max-page-size: 100
      disabled-spaces: []
```

灰度只禁某个空间：

```yaml
ai:
  kb:
    space:
      disabled-spaces:
        - kb-alice-c019c7
```

### 23.3 生效判据

1. gateway 日志出现 `Refresh keys changed: [ai.kb.space.*]`（Nacos 监听触发）；
2. 行为变化实测 7s 内可观测（gateway pid 不变）：
   - `disabled-spaces` 加入某 kbId → 该空间写接口 403「空间已停用，禁止写操作」，读接口 200；
   - 再发 `read-allowed-when-disabled: false` → 同一读接口 403「知识库空间已停用，只读检索已关闭」；
   - `rbac-enabled: false` → 非 owner 上传 403「仅空间所有者或管理员可操作该知识库」（旧逻辑文案）；
   - `quota-enabled: false` → 超限文件上传 200 SUCCESS；
3. 审计侧：`GET /internal/tool-audit/list?toolName=kb-space` 可见 `SPACE_DENIED`（拒绝）或 `QUOTA_EXCEEDED`（超限）。

> ⚠️ **Nacos 删键不会回落默认值**：`@ConfigurationProperties` 在 EnvironmentChangeEvent 上对同一实例重绑定，环境里消失的键保留旧值。复原请**显式下发默认值**，或重启 gateway。

### 23.4 PowerShell 运维命令

```powershell
$addr = if ($env:NACOS_DOCKER_ADDR) { $env:NACOS_DOCKER_ADDR } else { '127.0.0.1:18848' }
$content = Get-Content -Raw docs/nacos-p19-sample.yaml
Invoke-RestMethod -Method Post -Uri "http://$addr/nacos/v1/cs/configs" -Body @{
  dataId = 'rag-gateway.yaml'; group = 'DEFAULT_GROUP'; content = $content; type = 'yaml'
} | Out-Null

# 读取当前配置
Invoke-RestMethod -Uri "http://$addr/nacos/v1/cs/configs?dataId=rag-gateway.yaml&group=DEFAULT_GROUP"

# 查询空间审计（需内部令牌 + 管理员令牌）
$h = @{ 'X-Internal-Token' = 'rag-internal-2026'; 'X-Auth-Token' = $env:RAG_USER_TOKEN }
Invoke-RestMethod -Headers $h -Uri 'http://127.0.0.1:18180/internal/tool-audit/list?toolName=kb-space&page=0&size=20'
```

### 23.5 回滚

| 层 | 操作 | 效果 |
|---|---|---|
| 灰度 | `ai.kb.space.rbac-enabled=false` | 立即回旧单 owner 鉴权（免重启，已实测） |
| 灰度 | `ai.kb.space.quota-enabled=false` | 立即放开配额（不动数据） |
| 灰度 | `ai.kb.space.enabled=false` | 空间模块端点 503 |
| 配置 | `scripts/rag-retrieval-mode.ps1 -Mode reset` | `rag-gateway.yaml` 回 252 字节基线（sha1 `e7b743cd35e3`） |
| 代码 | `git revert <P19 commit>` | 回 P18 基线 `1cde06e`；V10 表保留，旧代码忽略成员表（`kb_space.status` 有默认值 `ACTIVE`） |

> 详见 `docs/adr/ADR-12-kb-space-rbac-quota.md` §11。
---

## 24. P20 混合检索多级缓存（18 键）

> 适用：`RetrievalCacheProperties`（前缀 `ai.kb.retrieval.cache`）。配置优先级：环境变量 `AI_KB_RETRIEVAL_CACHE_*`（addFirst 强制覆盖）> Nacos `rag-gateway.yaml` / `application.yml` > `RetrievalCacheEnvironmentPostProcessor` 内置默认值（addLast）。
> 生效方式：`@ConfigurationProperties` 重绑定 + 运行期判定，**除 key 前缀/预热线程外全部免重启**（已实测 4~7s 生效）。

### 24.1 键表

| 键 | 默认 | 热生效 | 说明 |
|---|---|---|---|
| `ai.kb.retrieval.cache.enabled` | `true` | ✅ | 缓存总开关；`false` → 装饰器 bypass，检索回退 P19；管理接口 503（`code=9999`「检索缓存已关闭」） |
| `ai.kb.retrieval.cache.l1-enabled` | `true` | ✅ | 本地 Caffeine 层开关 |
| `ai.kb.retrieval.cache.l2-enabled` | `true` | ✅ | Redis 分布式层开关 |
| `ai.kb.retrieval.cache.cache-reranked` | `true` | ✅ | 是否缓存「重排后」结果；`false` 且 P8 `rerank-enabled=true` 时装饰器直接跳过（不缓存） |
| `ai.kb.retrieval.cache.l1-ttl-seconds` | `30` | ✅ | L1 TTL（clamp 1–3600）；变更即重建 Caffeine 实例 |
| `ai.kb.retrieval.cache.l1-max-entries` | `2000` | ✅ | L1 容量（clamp 16–100000） |
| `ai.kb.retrieval.cache.l2-ttl-seconds` | `300` | ✅ | L2 TTL（clamp 1–86400） |
| `ai.kb.retrieval.cache.key-prefix` | `kb:retrieval:` | ⚠️ 需重启 | Redis key 前缀（改后旧缓存不可见，等同清空） |
| `ai.kb.retrieval.cache.max-result-size` | `20` | ✅ | 结果片数超过该值不写缓存（clamp 1–500） |
| `ai.kb.retrieval.cache.long-query-max-chars` | `200` | ✅ | 超长 query 不缓存（clamp 8–100000） |
| `ai.kb.retrieval.cache.blacklist-queries` | `[]` | ✅ | 问句黑名单（**完全匹配**、大小写不敏感、自动 trim）；命中即跳过缓存 |
| `ai.kb.retrieval.cache.mq-enabled` | `true` | ⚠️ 需重启 | 失效事件走 RabbitMQ 异步；`false` 时同步本地失效（装配期条件） |
| `ai.kb.retrieval.cache.preheat-enabled` | `true` | ✅ | 预热开关；`false` → `/preheat` 抛「预热能力已关闭」 |
| `ai.kb.retrieval.cache.preheat-max-queries` | `50` | ✅ | 单次预热 query 上限（clamp 1–500） |
| `ai.kb.retrieval.cache.preheat-timeout-seconds` | `120` | ✅ | 预热整体超时（clamp 5–3600），超时任务置 FAILED |
| `ai.kb.retrieval.cache.metrics-enabled` | `true` | ✅ | `false` → 不再向 Micrometer 累加（status 计数仍可读历史值） |
| `ai.kb.retrieval.cache.audit-enabled` | `true` | ✅ | `false` → 不写 `tool_name=kb-retrieval-cache` 审计 |
| `ai.kb.retrieval.cache.mq`（拓扑名） | — | — | 交换机 `rag.kb.cache.invalid.exchange` / 队列 `rag.kb.cache.invalid.queue` / rk `cache.invalid`，复用 `kbConnectionFactory` |

### 24.2 发布样例（从 252 字节基线整块替换，不可追加第二段 `ai:`）

```yaml
rag:
  meta:
    config-source: rag-nacos-container
    published-at: "2026-10-20"
ai:
  kb:
    retrieval:
      cache:
        enabled: true
        l1-enabled: true
        l2-enabled: true
        cache-reranked: true
        l1-ttl-seconds: 30
        l2-ttl-seconds: 300
        max-result-size: 20
        long-query-max-chars: 200
        blacklist-queries: []
```

只关 L2 / 加黑名单：

```yaml
ai:
  kb:
    retrieval:
      cache:
        l2-enabled: false
        blacklist-queries:
          - "报销标准是什么？"
```

> ⚠️ PowerShell / curl 传中文容易踩编码坑：**先写 UTF-8 文件再整块 publish**，publish 后回读校验 `MATCH`（中文用 `'报销' in content` 判断，控制台显示乱码不代表存储乱码）。

### 24.3 生效判据

1. gateway 日志出现 `Refresh keys changed: [ai.kb.retrieval.cache.*]`；
2. 行为变化 4~7s 内可观测（pid 不变）：
   - 同问句第二次 → `[RetrievalCache] L1 命中 ... 耗时Nms`；参数变更 → 新 key 且 `未命中已回源并写缓存 ... paramSig 变化`；
   - `l1-enabled=false` → 只出现 `L2 命中`；`l1-enabled=false + l2-enabled=false` → `未命中已回源（L1/L2 均已关闭，未写缓存）`；
   - `max-result-size=1` + 结果 5 片 → status `misses` 与 `skipped` 同步增长、`writes` 不变；
   - 长 query（> `long-query-max-chars`）或黑名单问句 → `skipped` 增长、无缓存日志；
   - `enabled=false` → 无任何 `[RetrievalCache]` 日志、计数不增长、写接口 503；
3. 失效侧：`grep '\[RetrievalCache\] (文档级失效|空间级失效|失效执行)'` 可见
   `文档级失效 scope=.. docId=.. L1=1 L2=1` 与 `失效执行 origin=mq`；
4. 审计：`GET /internal/tool-audit/list?toolName=kb-retrieval-cache` 可见
   `INVALIDATE_SPACE` / `INVALIDATE_ALL` / `PREHEAT_SUBMIT` / `PREHEAT_FAILED`（含 kbId + traceId）。

### 24.4 PowerShell 运维命令

```powershell
$addr = if ($env:NACOS_DOCKER_ADDR) { $env:NACOS_DOCKER_ADDR } else { '127.0.0.1:18848' }
$h = @{ 'X-Auth-Token' = $env:RAG_USER_TOKEN; 'X-Device-Fingerprint' = 'ops-1' }

# 缓存状态与命中率
Invoke-RestMethod -Headers $h -Uri 'http://127.0.0.1:18180/api/kb/retrieval-cache/status'

# 清空单空间 / 全局（需空间 ADMIN/OWNER / 平台管理员）
Invoke-RestMethod -Method Post -Headers $h -Uri 'http://127.0.0.1:18180/api/kb/retrieval-cache/invalidate?kbId=kb-alice&reason=manual'
Invoke-RestMethod -Method Post -Headers $h -Uri 'http://127.0.0.1:18180/api/kb/retrieval-cache/invalidate-all'

# 预热（body = query 数组）
Invoke-RestMethod -Method Post -Headers $h -ContentType 'application/json' -Body '["请假的流程是什么？"]' `
  -Uri 'http://127.0.0.1:18180/api/kb/retrieval-cache/preheat?kbId=kb-alice'
Invoke-RestMethod -Headers $h -Uri 'http://127.0.0.1:18180/api/kb/retrieval-cache/preheat/ph-xxxxxxx'

# Redis 侧核对
docker exec rag-redis redis-cli -a ragredis2026 --no-auth-warning --scan --pattern 'kb:retrieval:v1:*'
docker exec rag-redis redis-cli -a ragredis2026 --no-auth-warning ZCARD 'kb:retrieval:docidx:157'
```

### 24.5 回滚

| 层 | 操作 | 效果 |
|---|---|---|
| 灰度（优先） | `ai.kb.retrieval.cache.enabled=false` | 装饰器 bypass，检索回 P19（免重启，已实测） |
| 灰度 | `cache-reranked=false` | 重排开启时不缓存（保留代码，退化为「不缓存重排结果」） |
| 灰度 | `l1-enabled=false` / `l2-enabled=false` | 单层下线 |
| 配置 | `scripts/rag-retrieval-mode.ps1 -Mode reset` | `rag-gateway.yaml` 回 252 字节基线（sha1 `e7b743cd35e3`） |
| 代码 | `git revert <P20 commit>` | 回 P19 基线 `4dfba8d`；无新增 DB 表，无需数据清理 |
| 缓存清理 | `/invalidate-all` 或 Redis SCAN+DEL | 清空 `kb:retrieval:*` |

> 详见 `docs/adr/ADR-13-kb-retrieval-cache.md` §10。

---

## 25. P21 检索融合策略（8 键 + 兼容键，全部热刷新，2026-11-23）

> 详细设计见 `docs/adr/ADR-14-retrieval-fusion-strategy.md`。融合策略 SPI 在 rag-service，
> 管接口在 gateway：`GET /api/kb/fusion-strategy/{list,current}`、`POST /api/kb/fusion-strategy/switch`。

### 25.1 配置键

| 键 | 默认 | 说明 |
|---|---|---|
| `rag.retrieval.fusion.enabled` | true | SPI 总开关。**条件装配，需重启**；false 时检索回 P8 单一路径 |
| `rag.retrieval.fusion.name` | rrf | 策略名（yml 用此扁平键；Nacos 推荐 `strategy.name`，见 25.2 注意） |
| `rag.retrieval.fusion.strategy.name` | — | 策略名主键（**仅 Nacos 下发**，与 yml 标量 `fusion.strategy` 不冲突） |
| `rag.retrieval.fusion.strategy` | rrf | P8 兼容键（标量），优先级低于上面两个 |
| `rag.retrieval.fusion.rrf-k` | 60 | RRF k，clamp 1–1000；兼容 `rag.retrieval.rrf-k` |
| `rag.retrieval.fusion.vector-weight` | 0.5 | 向量权重，clamp 0–10；兼容 `rag.retrieval.fusion.alpha` |
| `rag.retrieval.fusion.bm25-weight` | 0.5 | BM25 权重，clamp 0–10；兼容 `rag.retrieval.fusion.beta` |
| `rag.retrieval.fusion.normalize` | true | 线性加权的单路 min-max 归一化开关（raw/rrf 不读） |
| `rag.retrieval.fusion.enabled-strategies` | 空 | 灰度启用列表（逗号分隔字符串；空=全启用） |
| `rag.retrieval.fusion.metrics-enabled` | true | 指标开关（关闭不影响功能） |

环境变量覆盖（`RetrievalFusionEnvironmentPostProcessor`，order=MIN+36）：
`RAG_RETRIEVAL_FUSION_{ENABLED,NAME,STRATEGY_NAME,RRF_K,VECTOR_WEIGHT,BM25_WEIGHT,NORMALIZE,ENABLED_STRATEGIES,METRICS_ENABLED}`。

### 25.2 Nacos 样例（追加到既有 `rag:` 下，勿重复顶层 `rag:`）

```yaml
rag:
  retrieval:
    fusion:
      strategy:
        name: linear-weight   # rrf | linear-weight | raw（支持别名 weighted/linear/raw-score）
      rrf-k: 60
      vector-weight: 0.6
      bm25-weight: 0.4
      normalize: true
      enabled-strategies: "rrf,linear-weight"   # 字符串！不要写成 YAML 列表
```

> 注意：
> 1. 网关 yml 已有标量 `rag.retrieval.fusion.strategy`（P8），所以 **`fusion.strategy.name` 只能放 Nacos**；
>    本地 yml 用扁平 `rag.retrieval.fusion.name`。
> 2. `enabled-strategies` 写成 YAML 列表会被拍平成 `key[0]`，热刷新读不到，必须用字符串。
> 3. Nacos 删键不会回落默认值（P19 教训），复位请整块重发 252 字节基线。

### 25.3 生效判据

1. 检索日志（每次检索一行聚合 + 每分片一行）：
   `[FusionStrategy] 生效策略=linear-weight 参数=linear-weight(k=30,vw=0.8,bw=0.2,norm=false,enabled=[]) 向量20片 BM2511片 融合29片 耗时2ms degraded=false signature=e0ac9cb37f1a`
   `[FusionStrategy] 策略=linear-weight 排名=1 分片=157:0 向量=0.7560 bm25=3.8886 融合=1.3825 源=both`
2. 缓存隔离：`[RetrievalCache]` 的 key 第 6 段即 `strategySig`，改策略/改权重后 key 变化即 miss；
3. 接口：`GET /api/kb/fusion-strategy/current` 的 `current.signature` + `metrics`；
4. 降级：`生效策略=rrf(降级:<请求值>) degraded=true` + WARN「策略 X 不存在 / 已被灰度禁用 / 执行异常」；
5. 审计：`GET /internal/tool-audit/list?toolName=kb-fusion-strategy` 可见
   `STRATEGY_CHANGED` / `PARAMS_CHANGED` / `SWITCH_REQUESTED`（含 traceId `fusion-<millis>`、userId=nacos）。

### 25.4 PowerShell 运维命令

```powershell
# 1) 下发策略名（整块内容 = 252 字节基线 + rag.retrieval.fusion.strategy.name）
$content = @"
# rag-gateway.yaml - published by Nacos config center (2026-10-20 container baseline)
rag:
  meta:
    config-source: rag-nacos-container
    published-at: "2026-10-20"
  retrieval:
    fusion:
      strategy:
        name: raw
"@
$body = @{ dataId = 'rag-gateway.yaml'; group = 'DEFAULT_GROUP'; type = 'yaml'; content = $content }
Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:18848/nacos/v1/cs/configs' -Body $body

# 2) 查看当前策略与指标快照（任意登录用户）
$h = @{ 'X-Auth-Token' = $env:RAG_USER_TOKEN; 'X-Device-Fingerprint' = 'ops-1' }
Invoke-RestMethod -Headers $h -Uri 'http://127.0.0.1:18180/api/kb/fusion-strategy/current'

# 3) 管理员「切换申请」：校验 + 审计 + 返回应下发的 Nacos 键值（不直接改配置）
Invoke-RestMethod -Method Post -Headers $h `
  -Uri 'http://127.0.0.1:18180/api/kb/fusion-strategy/switch?name=linear-weight&reason=quality-ab'

# 4) 日志判据
#    Select-String -Path logs\gateway.log -Pattern '\[FusionStrategy\] (生效策略|策略=)' -Encoding utf8
```

### 25.5 回滚

| 层 | 操作 | 效果 |
|---|---|---|
| 灰度（优先） | Nacos `rag.retrieval.fusion.strategy.name=rrf` | 下一次检索回基线 RRF（免重启，已实测） |
| 灰度 | `rag.retrieval.fusion.enabled=false` | SPI 关闭（需重启），检索走 P8 单一路径 |
| 配置 | 重发 252 字节基线（或 `scripts/rag-retrieval-mode.ps1 -Mode reset` 后再清受管块） | 参数复位 |
| 缓存 | `POST /api/kb/retrieval-cache/invalidate-all` | 清 `kb:retrieval:*`，消除策略签名残留 |
| 代码 | `git revert <P21 commit>` | 回 P20 基线 `46203e9`；无新增 DB 表、无数据变更 |

## 26. P22 检索 A/B 实验框架配置（`rag.retrieval.experiment.*`，6 键，全部热刷新，2026-11-23）

### 26.1 配置键

| 键 | 默认 | 说明 | 热刷新 |
|---|---|---|---|
| `rag.retrieval.experiment.enabled` | false | 实验框架总开关；false 时路由恒为基线，检索链路与 P21 完全一致 | 是 |
| `rag.retrieval.experiment.bucket-by` | query | 分桶维度：query（归一化问句）/ user（当前用户）/ kbId（整空间固定分桶） | 是 |
| `rag.retrieval.experiment.metrics-enabled` | true | 是否写 Micrometer 实验指标 | 是 |
| `rag.retrieval.experiment.audit-enabled` | true | 是否写 kb-experiment 审计 | 是 |
| `rag.retrieval.experiment.max-variants` | 5 | 单实验最大分组数，超出整条实验被拒 | 是 |
| `rag.retrieval.experiment.experiments` | [] | 实验列表（见 26.2） | 是 |

环境变量映射（ExperimentEnvironmentPostProcessor，order=HIGHEST_PRECEDENCE+38）：RAG_RETRIEVAL_EXPERIMENT_ENABLED / _BUCKET_BY / _METRICS_ENABLED / _AUDIT_ENABLED / _MAX_VARIANTS。

### 26.2 实验列表结构

```yaml
rag:
  retrieval:
    experiment:
      enabled: true
      bucket-by: query
      metrics-enabled: true
      audit-enabled: true
      max-variants: 5
      experiments:
        - exp-id: exp1                 # 唯一 ID；重复会被拒绝
          name: "P22-retrieval-ab-30"
          enabled: true
          kb-ids:                      # 白名单；空=不命中，"*"=全部
            - kb-alice
          traffic-percent: 30          # 0-100，越界整条拒绝
          variants:
            - version: variant-A
              fusion-strategy: linear-weight   # rrf / linear-weight / raw
              rrf-k: 30
              vector-weight: 0.9
              bm25-weight: 0.1
              normalize: true          # 可省略，省略=不覆盖
              vector-top-k: 20
              bm25-top-k: 20
              rerank-enabled: false
```

约束：同一 kbId 只能出现在一个实验里，冲突时**后加载的实验整条拒绝**（日志 WARN [Experiment] 实验 exp2 与实验 exp1 冲突（kb-alice 已归属 exp1），拒绝加载，/list.rejected 可见原因）。

### 26.3 生效判据

1. GET /api/kb/experiment/list（需登录）→ enabled=true、experiments 命中项、rejected=[]。
2. 检索日志出现 [Experiment] 路由 kb=kb-alice exp=exp1 version=variant-A baseline=false percent=30 bucket=27 signature=42d09a5e92ee。
3. 融合日志对应变为 [FusionStrategy] 生效策略=linear-weight 参数=linear-weight(k=30,vw=0.9,bw=0.1,...)；基线仍 rrf(k=60,vw=0.5,bw=0.5)。
4. 缓存 key 由 8 段变 9 段（末段即 experimentSig），例如 kb:retrieval:v1:kb-alice:811e732fecc4:ce69767048ae:5aa2a8c9a143cafb:8e9226f042f7:42d09a5e92ee；experimentSig 为空时严格保持 8 段（P21 兼容）。
5. GET /api/kb/experiment/list 的 metrics.group/hit/miss/cost 按 expId/version 分组。

### 26.4 管理接口

| 方法 | 路径 | 说明 | 权限 |
|---|---|---|---|
| GET | /api/kb/experiment/list | 实验列表 + rejected + overrides + metrics | 登录用户 |
| GET | /api/kb/experiment/current?kbId=&query= | 预演某空间+问句命中版本 | 登录用户 |
| POST | /api/kb/experiment/update?expId=&trafficPercent=&enabled= | 在线切量/启停（进程内，重启失效） | 平台 ADMIN |
| POST | /api/kb/experiment/stop?expId= | 停单实验 | 平台 ADMIN |
| POST | /api/kb/experiment/stop-all | 一键关闭全部实验 | 平台 ADMIN |
| POST | /api/kb/experiment/reset-overrides | 清空进程内覆盖（恢复 Nacos 真源） | 平台 ADMIN |

非管理员返回业务码 1003（HTTP 200 + code，项目统一约定）。update/stop 只改进程内 ExperimentOverrides，持久化请改 Nacos 实验列表。

### 26.5 PowerShell 运维示例

```powershell
# 发布实验配置（基于当前内容追加，避免丢键）
$base = (Invoke-RestMethod "http://127.0.0.1:18848/nacos/v1/cs/configs?dataId=rag-gateway.yaml&group=DEFAULT_GROUP").TrimEnd()
$nl = [Environment]::NewLine
$exp = @"
  retrieval:
    experiment:
      enabled: true
      bucket-by: query
      experiments:
        - exp-id: exp1
          name: "P22-retrieval-ab-30"
          enabled: true
          kb-ids: [kb-alice]
          traffic-percent: 30
          variants:
            - version: variant-A
              fusion-strategy: linear-weight
              rrf-k: 30
              vector-weight: 0.9
              bm25-weight: 0.1
              rerank-enabled: false
"@
Invoke-RestMethod -Method Post "http://127.0.0.1:18848/nacos/v1/cs/configs" -Body @{
  dataId='rag-gateway.yaml'; group='DEFAULT_GROUP'; type='yaml'; content=($base + $nl + $exp)
}
Start-Sleep -Seconds 3

# 验证
$h = @{ "X-Auth-Token" = $token; "X-Device-Fingerprint" = "ops" }
Invoke-RestMethod -Headers $h "http://127.0.0.1:18180/api/kb/experiment/list"
```

> 注意：Nacos 单机存在约 1s 读后写延迟，连续下发多版配置时请间隔 3s 并回读内容再断言。

### 26.6 回滚

1. 软回滚：Nacos 下发 rag.retrieval.experiment.enabled=false（或整块还原 252 字节基线）→ 立即回到 P21 行为，检索 key 恢复 8 段。
2. 单实验：POST /api/kb/experiment/stop?expId=exp1。
3. 缓存：POST /api/kb/retrieval-cache/invalidate-all（平台管理员）清除带 experimentSig 的旧 key。
4. 代码：git revert <P22 commit> → 回到 677cab7，无 DB 迁移。

## 27. P23 检索质量评估配置（`rag.retrieval.evaluation.*`，11 键，全部热刷新，2026-11-23）

### 27.1 配置键

| 键 | 默认 | 说明 | 热刷新 |
|---|---|---|---|
| `rag.retrieval.evaluation.enabled` | false | 采样总开关；false 时零采样、派单/打分/建任务返回 503 code=9999，检索链路与 P22 完全一致 | 是 |
| `rag.retrieval.evaluation.sample-rate` | 0.1 | 采样比例 0–1（clamp）；1.0=全采 | 是 |
| `rag.retrieval.evaluation.max-samples-per-kb` | 2000 | 单空间样本上限，写入前 countByKbId 判定，超限丢弃并 WARN | 是 |
| `rag.retrieval.evaluation.queue-size` | 512 | 异步写队列软上限（1–100000），实时读取，不等重启 | 是 |
| `rag.retrieval.evaluation.dedup-window-seconds` | 60 | 同 key（kb+归一化query+expId+version）去重窗口；0=不去重 | 是 |
| `rag.retrieval.evaluation.sample-top-chunks` | 5 | 融合结果落库条数（1–50） | 是 |
| `rag.retrieval.evaluation.max-page-size` | 50 | 样本分页上限（1–200） | 是 |
| `rag.retrieval.evaluation.export-max-rows` | 5000 | 报表/CSV 导出最大行数（1–50000） | 是 |
| `rag.retrieval.evaluation.annotation-enabled` | true | 派单/打分开关 | 是 |
| `rag.retrieval.evaluation.audit-enabled` | true | kb-evaluation 审计开关 | 是 |
| `rag.retrieval.evaluation.metrics-enabled` | true | Micrometer 指标开关 | 是 |

环境变量映射（EvaluationEnvironmentPostProcessor，order=`HIGHEST_PRECEDENCE+40`）：`RAG_RETRIEVAL_EVALUATION_ENABLED` / `_SAMPLE_RATE` / `_MAX_SAMPLES_PER_KB` / `_QUEUE_SIZE` / `_DEDUP_WINDOW_SECONDS` / `_MAX_PAGE_SIZE` / `_EXPORT_MAX_ROWS` / `_ANNOTATION_ENABLED` / `_AUDIT_ENABLED` / `_METRICS_ENABLED`。

### 27.2 配置样例

```yaml
rag:
  retrieval:
    evaluation:
      enabled: true
      sample-rate: 0.3
      max-samples-per-kb: 2000
      queue-size: 512
      dedup-window-seconds: 60
      sample-top-chunks: 5
      max-page-size: 50
      export-max-rows: 5000
      annotation-enabled: true
      audit-enabled: true
      metrics-enabled: true
```

> dataId 仍是 `rag-gateway.yaml`。片段必须与 `retrieval.experiment` 一起下发（YAML 顶层重复键会被静默丢弃，分两次发会互相覆盖），建议从 252 字节基线整块拼装后一次 POST。

### 27.3 生效判据

1. `GET /api/kb/evaluation/status` → `enabled`/`sampleRate`/`queueSize` 与 Nacos 一致，且 `queueDepth`/`submitted`/`written`/`dropped` 计数可见。
2. 检索后日志出现 `[Evaluation] 样本入库 sampleId=… kb=… exp=…/… cache=HIT_L1|HIT_L2|MISS hit=… cost=…ms traceId=…`。
3. `GET /api/kb/evaluation/task/samples` 能看到样本的 `strategySig`/`experimentSig`/`cacheStatus`/`latencyMs` 与 `fused` 分片（含正文截断）。
4. 关采样：`enabled=false` 后连续检索样本总数不变、无 `[Evaluation]` 日志，检索耗时与 P22 一致。
5. 队列溢出：`submitted` 增长而 `written=0`、`dropped` 增长，日志 `[Evaluation] 采样队列已满，丢弃样本（不阻塞检索）`，检索仍 200。

### 27.4 管理接口

| 方法 | 路径 | 说明 | 权限 |
|---|---|---|---|
| GET | /api/kb/evaluation/status | 开关、队列计数、任务/样本/工单/打分总量、指标快照 | 登录用户 |
| POST | /api/kb/evaluation/task/create | 建任务（绑定该空间最近 N 条未绑定样本） | 平台 ADMIN |
| GET | /api/kb/evaluation/task/list?kbId= | 任务列表（非管理员仅返回自己管理的空间） | 登录用户 |
| POST | /api/kb/evaluation/task/stop | 停用任务（不再分配新工单） | 空间 ADMIN+ |
| GET | /api/kb/evaluation/task/samples?taskId=&version=&page=&size= | 样本分页 | 空间 READER+ |
| POST | /api/kb/evaluation/ticket/assign | 派单（受派人需 EDITOR+，幂等） | 空间 ADMIN+ |
| POST | /api/kb/evaluation/ticket/submit | 三维打分 1–5 + 备注 + 坏样本 | 空间 EDITOR+ |
| GET | /api/kb/evaluation/ticket/mine | 我的待标注工单 | 登录用户 |
| GET | /api/kb/evaluation/report?taskId=&kbId=&expId= | A/B 分组报表（平均分/坏样本率/耗时/P95/缓存命中率） | 空间 READER+ |
| GET | /api/kb/evaluation/export?taskId= | CSV 快照（UTF-8 BOM） | 平台 ADMIN |

越权统一 HTTP 200 + `code=1003`（控制器级 `@ExceptionHandler(KbAccessDeniedException.class)`，不受全局 403 advice 影响）；功能关闭时写接口返回 503 + `code=9999`。

### 27.5 指标与审计

- 指标：`kb.retrieval.evaluation.sampled{kbId,expId,version}`、`.annotation.score{dimension,score}`、`.bad_sample{badType}`、`.queue.delay`、`.queue.drop`、`.write.failed`、`.dedup`。
- 审计（agent_tool_audit，tool_name=kb-evaluation）：EVALUATION_TASK_CREATED、EVALUATION_TASK_STOPPED、EVALUATION_TICKET_ASSIGNED、EVALUATION_SCORE_SUBMITTED、EVALUATION_EXPORTED。
- 查询：`GET /internal/tool-audit/list?toolName=kb-evaluation`（带 `X-Internal-Token: rag-internal-2026` + `X-Auth-Token`）。

### 27.6 PowerShell 运维示例

```powershell
# 1) 读取 252 字节基线并拼装 evaluation + experiment 片段（一次 POST，避免互相覆盖）
$base = (Invoke-RestMethod "http://127.0.0.1:18848/nacos/v1/cs/configs?dataId=rag-gateway.yaml&group=DEFAULT_GROUP").TrimEnd()
$nl = [Environment]::NewLine
$frag = @"
  retrieval:
    evaluation:
      enabled: true
      sample-rate: 0.3
      queue-size: 512
      dedup-window-seconds: 60
"@
Invoke-RestMethod -Method Post "http://127.0.0.1:18848/nacos/v1/cs/configs" -Body @{
  dataId='rag-gateway.yaml'; group='DEFAULT_GROUP'; type='yaml'; content=($base + $nl + $frag)
}
Start-Sleep -Seconds 3

# 2) 看开关与队列
$h = @{ "X-Auth-Token" = $token; "X-Device-Fingerprint" = "ops" }
Invoke-RestMethod -Headers $h "http://127.0.0.1:18180/api/kb/evaluation/status"

# 3) 建任务 → 派单 → 打分
Invoke-RestMethod -Method Post -Headers $h -ContentType "application/json" "http://127.0.0.1:18180/api/kb/evaluation/task/create" -Body '{"taskName":"P23周报","kbId":"kb-alice","expId":"baseline","sampleLimit":50}'
Invoke-RestMethod -Method Post -Headers $h -ContentType "application/json" "http://127.0.0.1:18180/api/kb/evaluation/ticket/assign" -Body '{"taskId":1,"sampleIds":[53,54],"assignee":"bob"}'

# 4) 报表与导出
Invoke-RestMethod -Headers $h "http://127.0.0.1:18180/api/kb/evaluation/report?kbId=kb-alice"
Invoke-WebRequest -Headers $h "http://127.0.0.1:18180/api/kb/evaluation/export?taskId=1" -OutFile .\evaluation-task-1.csv
```

> 连续登录会触发 `/api/auth/login` 的 Sentinel 限流（返回 data=null），脚本应缓存 token 复用；Nacos 单机读后写有约 1s 延迟，回读校验后再断言。

### 27.7 回滚

1. 软回滚（优先，免重启）：`rag.retrieval.evaluation.enabled=false` → 停止采样，存量样本/工单只读可查，检索链路回到 P22。
2. 任务级：`POST /api/kb/evaluation/task/stop`（body `{"taskId":N}`）。
3. 代码：`git revert <P23 commit>` → 回 `2eea881`。
4. 数据：四表为独立表，可 `TRUNCATE rag_annotation_score, rag_annotation_ticket, rag_retrieval_sample, rag_evaluation_task`；业务表不受影响。

## 28. P24 检索负反馈闭环配置（`rag.retrieval.feedback.*`，13 键，全部热刷新，2026-11-23）

### 28.1 配置键

| 键 | 默认 | 说明 | 热刷新 |
|---|---|---|---|
| `rag.retrieval.feedback.enabled` | true | 反馈总开关；false 时提交 503（`FEEDBACK_DISABLED`），存量反馈可读，检索/评估链路不受影响 | 是 |
| `rag.retrieval.feedback.reflow-enabled` | true | 回流开关；false 时只收集反馈（`skipReason=reflow-disabled`），不写评估样本 | 是 |
| `rag.retrieval.feedback.dedupe-window-seconds` | 300 | 同 `(kbId, 归一化 query)` 去重窗口，0=不去重 | 是 |
| `rag.retrieval.feedback.daily-reflow-limit-per-kb` | 20 | 单空间每日回流上限（<=0 不限），超出只 WARN 不报错 | 是 |
| `rag.retrieval.feedback.queue-size` | 256 | 异步回流队列容量（1–100000），满则丢弃且不阻塞问答 | 是 |
| `rag.retrieval.feedback.max-retries` | 3 | 落库失败重试次数（0–10） | 是 |
| `rag.retrieval.feedback.retry-backoff-ms` | 200 | 重试间隔毫秒（0–60000） | 是 |
| `rag.retrieval.feedback.editor-reflow-only` | true | true 时仅 EDITOR/OWNER/平台 ADMIN 的负反馈自动回流 | 是 |
| `rag.retrieval.feedback.max-remark-length` | 500 | 备注截断长度（1–2000） | 是 |
| `rag.retrieval.feedback.sample-top-chunks` | 5 | 回流样本保存的召回分片条数（1–50） | 是 |
| `rag.retrieval.feedback.audit-enabled` | true | 审计开关（`tool_name=kb-feedback`） | 是 |
| `rag.retrieval.feedback.metrics-enabled` | true | Micrometer 指标开关 | 是 |
| `rag.retrieval.feedback.max-page-size` | 50 | 反馈列表分页上限（1–500） | 是 |

环境变量映射（`FeedbackEnvironmentPostProcessor`，order=`HIGHEST_PRECEDENCE+42`）：`RAG_RETRIEVAL_FEEDBACK_ENABLED` / `_REFLOW_ENABLED` / `_DEDUPE_WINDOW_SECONDS` / `_DAILY_REFLOW_LIMIT_PER_KB` / `_QUEUE_SIZE` / `_MAX_RETRIES` / `_RETRY_BACKOFF_MS` / `_EDITOR_REFLOW_ONLY` / `_MAX_REMARK_LENGTH` / `_SAMPLE_TOP_CHUNKS` / `_AUDIT_ENABLED` / `_METRICS_ENABLED` / `_MAX_PAGE_SIZE`。

### 28.2 配置样例

```yaml
rag:
  retrieval:
    feedback:
      enabled: true
      reflow-enabled: true
      dedupe-window-seconds: 300
      daily-reflow-limit-per-kb: 20
      queue-size: 256
      max-retries: 3
      retry-backoff-ms: 200
      editor-reflow-only: true
      max-remark-length: 500
      sample-top-chunks: 5
      audit-enabled: true
      metrics-enabled: true
      max-page-size: 50
```

> dataId 仍是 `rag-gateway.yaml`。片段必须与 `retrieval.evaluation` / `retrieval.experiment` 一起下发（YAML 顶层重复键会被静默丢弃，分两次发会互相覆盖），建议从 252 字节基线整块拼装后一次 POST。

### 28.3 生效判据

1. `GET /api/kb/feedback/status` → `enabled/reflowEnabled/dedupeWindowSeconds/dailyReflowLimitPerKb/queueSize/queue.limit` 与 Nacos 一致，`submitted/reflowed/dropped/failed/retried` 计数可见。
2. 提交负反馈（如 `HALLUCINATION`）→ 返回 `reflow=queued`，日志 `[Feedback] 受理 kb=… type=… reflow=queued reason=null depth=…`；随后日志 `[Feedback] 回流样本入库 sampleId=… attempt=1`。
3. `GET /api/kb/feedback/sample-backlog?kbId=kb-alice` → `totalReflowed/reflowedToday/dailyLimit/remainingToday` 与库内 `source=USER_FEEDBACK` 行数一致。
4. 关回流：`reflow-enabled=false` 后提交仍 200，但 `skipReason=reflow-disabled`，样本表行数不变。
5. 队列溢出：`queue-size=1` 且写端被阻塞（如 `LOCK TABLES rag_retrieval_sample WRITE`）时，后续提交 `skipReason=queue-full`，日志 `[Feedback] 反馈队列已满，丢弃（不阻塞问答） dropped=…`，问答接口不受影响。
6. 写库持续失败：`RENAME TABLE rag_retrieval_sample TO rag_retrieval_sample_bak` 后提交 → 三次重试日志 + `回流重试耗尽（已丢弃，不影响问答）` + 审计 `FEEDBACK_RETRY_FAILED`（`success=false`）。

### 28.4 管理接口

| 方法 | 路径 | 说明 | 权限 |
|---|---|---|---|
| POST | /api/kb/feedback/submit | 提交单轮反馈（旁路，不阻塞会话） | 空间 READER+，仅本人会话 |
| GET | /api/kb/feedback/list?kbId=&sessionId=&type=&page=&size= | 空间汇总 / 我的反馈（`scope=SELF/ALL`） | 空间 ADMIN+ 或平台 ADMIN；普通成员仅本人 |
| GET | /api/kb/feedback/sample-backlog?kbId= | 待回流样本统计（`Counter(source)` 含 AUTO_SAMPLE/USER_FEEDBACK） | 空间 EDITOR+ |
| GET | /api/kb/feedback/status | 开关/队列/指标快照 | 登录用户 |

越权统一 HTTP 200 + `code=1003`（控制器级 `@ExceptionHandler(KbAccessDeniedException.class)`）；参数非法 `code=2019`（`FEEDBACK_INVALID`）；功能关闭提交 503。

### 28.5 指标与审计

- 指标：`kb.retrieval.feedback.submit{kbId,expId,feedbackType}`、`.reflow`、`.dedupe.drop`、`.retry`。
- 审计（agent_tool_audit，tool_name=kb-feedback）：FEEDBACK_SUBMITTED、FEEDBACK_REFLOED、FEEDBACK_RETRY_FAILED（后者 success=false、errorType=FEEDBACK_RETRY_FAILED）。
- 查询：`GET /internal/tool-audit/list?toolName=kb-feedback`（带 `X-Internal-Token: rag-internal-2026` + `X-Auth-Token`）。

### 28.6 PowerShell 运维示例

```powershell
# 1) 从 252 字节基线拼装 feedback 片段（与 evaluation/experiment 一次 POST）
$base = (Invoke-RestMethod "http://127.0.0.1:18848/nacos/v1/cs/configs?dataId=rag-gateway.yaml&group=DEFAULT_GROUP").TrimEnd()
$nl = [Environment]::NewLine
$frag = @"
  retrieval:
    feedback:
      enabled: true
      reflow-enabled: true
      dedupe-window-seconds: 300
      daily-reflow-limit-per-kb: 20
      queue-size: 256
"@
Invoke-RestMethod -Method Post "http://127.0.0.1:18848/nacos/v1/cs/configs" -Body @{
  dataId='rag-gateway.yaml'; group='DEFAULT_GROUP'; type='yaml'; content=($base + $nl + $frag)
}
Start-Sleep -Seconds 3

# 2) 状态与统计
$h = @{ "X-Auth-Token" = $token; "X-Device-Fingerprint" = "ops" }
Invoke-RestMethod -Headers $h "http://127.0.0.1:18180/api/kb/feedback/status"
Invoke-RestMethod -Headers $h "http://127.0.0.1:18180/api/kb/feedback/sample-backlog?kbId=kb-alice"

# 3) 提交负反馈
Invoke-RestMethod -Method Post -Headers $h -ContentType "application/json" "http://127.0.0.1:18180/api/kb/feedback/submit" -Body '{"kbId":"kb-alice","type":"HALLUCINATION","sessionId":52,"messageId":"msg-1","query":"请假流程","remark":"编造了天数"}'
```

> 连续登录会触发 `/api/auth/login` 的 Sentinel 限流（返回 data=null），脚本应缓存 token 复用；Nacos 单机读后写有约 1s 延迟，回读校验后再断言。

### 28.7 回滚

1. 软回滚（优先，免重启）：`rag.retrieval.feedback.reflow-enabled=false` → 只收集不回流；`rag.retrieval.feedback.enabled=false` → 提交 503，P23 评估与检索链路不受影响。
2. 整块还原：Nacos 恢复 252 字节基线（`rag-gateway.yaml`），13 键回默认值。
3. 代码：`git revert <P24 commit>` → 回 `50fe41d`（P23 基线）。
4. 数据（可选）：`ALTER TABLE rag_retrieval_sample DROP COLUMN source, DROP COLUMN feedback_type, DROP COLUMN session_id, DROP COLUMN message_id, DROP COLUMN feedback_operator;`（会丢失反馈样本，建议先导出）。
---

## 29. P25 检索异常诊断 + 告警工单配置（rag.diagnose / rag.alarm.push）

### 29.1 配置项表

| 键 | 默认 | 热生效 | 说明 |
|---|---|---|---|
| `rag.diagnose.enabled` | false | ✅ | 诊断总开关；false=调度跳轮、`POST /api/kb/diagnose/run` 返回 503 code=2023，检索/评估/反馈/实验链路不受影响 |
| `rag.diagnose.window-minutes` | 5 | ✅ | 统计窗口（分钟） |
| `rag.diagnose.fixed-delay-ms` | 300000 | ❌ 需重启 | `@Scheduled` 注册期参数 |
| `rag.diagnose.initial-delay-ms` | 60000 | ❌ 需重启 | 首轮延迟 |
| `rag.diagnose.max-samples` | 5000 | ✅ | 单轮最多取样条数（取窗口尾部） |
| `rag.diagnose.min-samples` | 5 | ✅ | 分组最小样本数，低于则不出告警 |
| `rag.diagnose.recall-min-hits` | 1 | ✅ | `hitCount <= 该值` 记为低召回 |
| `rag.diagnose.low-recall-ratio` | 0.5 | ✅ | 低召回占比阈值 → LOW_RECALL |
| `rag.diagnose.excessive-recall-avg-hits` | 8.0 | ✅ | 平均命中过高阈值 → EXCESSIVE_RECALL |
| `rag.diagnose.neg-feedback-ratio` | 0.15 | ✅ | 负反馈占比阈值 → NEG_FEEDBACK_SPIKE |
| `rag.diagnose.high-score-invalid-min-hits` | 3.0 | ✅ | 高分无效：命中下限 |
| `rag.diagnose.high-score-invalid-usefulness` | 3.0 | ✅ | 高分无效：有用性上限 |
| `rag.diagnose.cache-hit-rate-floor` | 0.2 | ✅ | 缓存命中率下限 → CACHE_HIT_DROP |
| `rag.diagnose.p95-latency-ms` | 5000 | ✅ | P95 延迟阈值 → TIMEOUT_SPIKE |
| `rag.diagnose.timeout-ms` | 3000 | ✅ | 单条超时判定线 |
| `rag.diagnose.timeout-ratio` | 0.2 | ✅ | 超时占比阈值 → TIMEOUT_SPIKE |
| `rag.diagnose.empty-recall-ratio` | 0.5 | ✅ | 零召回占比阈值 → INDEX_ABNORMAL |
| `rag.diagnose.strategy-divergence-delta` | 0.25 | ✅ | 策略/实验组负反馈占比差值阈值 → STRATEGY_DIVERGENCE |
| `rag.diagnose.tool-failure-count` | 3 | ✅ | 窗口内工具失败次数阈值 → TOOL_CALL_ERROR（全局工单） |
| `rag.diagnose.dedupe-seconds` | 60 | ✅ | 同空间+同根因+同规则去噪窗口；0=不去噪 |
| `rag.diagnose.max-open-tickets` | 50 | ✅ | OPEN 工单上限；超限只落审计不新增（0=不限） |
| `rag.diagnose.silence-minutes` | 60 | ✅ | 静默默认时长（接口未传 minutes 时） |
| `rag.diagnose.suppress-hours` | 24 | ✅ | 单条抑制默认时长 |
| `rag.diagnose.max-page-size` | 50 | ✅ | 列表分页上限 |
| `rag.diagnose.export-max-rows` | 2000 | ✅ | CSV 导出行数上限 |
| `rag.diagnose.lock-ttl-seconds` | 120 | ✅ | 诊断分布式锁 TTL |
| `rag.diagnose.audit-enabled` | true | ✅ | 审计开关（`tool_name=kb-alarm`） |
| `rag.diagnose.metrics-enabled` | true | ✅ | Micrometer 指标开关 |
| `rag.diagnose.rules.<name>` | true | ✅ | 规则独立开关：recall-quality / feedback-precision / performance / index-strategy / tool-call |
| `rag.alarm.push.enabled` | false | ✅ | 推送总开关；false=只入库不推送（pushState=SKIPPED） |
| `rag.alarm.push.log-enabled` | true | ✅ | 内置日志渠道（WARN `[Alarm] 工单触发 ...`） |
| `rag.alarm.push.webhook-enabled` | false | ✅ | Webhook 渠道开关 |
| `rag.alarm.push.webhook-url` | 空 | ✅ | Webhook 地址（POST JSON） |
| `rag.alarm.push.timeout-ms` | 3000 | ✅ | Webhook 超时（clamp 500–30000） |

> 环境变量覆盖：`RAG_DIAGNOSE_*` / `RAG_ALARM_PUSH_*`（yml 内已为每个键声明默认值）。**注意**：一旦用 env/命令行显式传入某键，其优先级高于 Nacos，该键的热刷新会失效（P14 同款坑），门禁热刷新必须用未覆盖的进程验证。

### 29.2 Nacos 发布样例（dataId `rag-gateway.yaml`，必须 2 空格缩进）

```yaml
rag:
  diagnose:
    enabled: true
    window-minutes: 5
    low-recall-ratio: 0.6
    neg-feedback-ratio: 0.6
    empty-recall-ratio: 0.6
    dedupe-seconds: 60
    max-open-tickets: 50
    rules:
      recall-quality: true
      feedback-precision: true
      performance: true
      index-strategy: true
      tool-call: true
  alarm:
    push:
      enabled: true
      log-enabled: true
```

> YAML 同级子键必须与 `rag:` 下已有子键同缩进（本项目 gateway yml 的 `rag` 子段为 4 空格，Nacos 侧按整份文档重建时用 2 空格或与基线一致即可，关键是**同一层级的键缩进必须一致**）。曾因写成不同缩进导致 `Refresh keys changed: []` 且配置静默不生效。

### 29.3 生效判据

1. 日志出现 `Refresh keys changed: [rag.diagnose.enabled, ...]`；
2. `GET /api/kb/diagnose/status` 中 `enabled/windowMinutes/dedupeSeconds/maxOpenTickets` 等即时变化（同一 pid，无需重启）；
3. `POST /api/kb/diagnose/run`（平台 ADMIN）返回的 `threshold`/行为随阈值变化，例如 `low-recall-ratio=0.6` 时工单 `thresholdValue=0.6`；
4. 关总开关后 `/run` 返回 HTTP 503 + `code=2023`，且 `rag_alarm_ticket` 行数不再增长。

### 29.4 PowerShell 运维命令

```powershell
# 查看诊断与推送运行态
curl.exe -s "http://127.0.0.1:18180/api/kb/diagnose/status" -H "X-Auth-Token: $token" -H "X-Device-Fingerprint: ops"

# 手动触发一轮（平台管理员）
curl.exe -s -X POST "http://127.0.0.1:18180/api/kb/diagnose/run?kbId=kb-alice" -H "X-Auth-Token: $token" -H "X-Device-Fingerprint: ops"

# 工单列表 / 详情 / 处理 / 静默 / 抑制
curl.exe -s "http://127.0.0.1:18180/api/kb/diagnose/tickets?spaceId=kb-alice&status=OPEN" -H "X-Auth-Token: $token"
curl.exe -s -X POST "http://127.0.0.1:18180/api/kb/diagnose/tickets/16/resolve" -H "Content-Type: application/json" -d '{"note":"已修复"}' -H "X-Auth-Token: $token"
curl.exe -s -X POST "http://127.0.0.1:18180/api/kb/diagnose/tickets/16/silence" -H "Content-Type: application/json" -d '{"minutes":30}' -H "X-Auth-Token: $token"
curl.exe -s -X POST "http://127.0.0.1:18180/api/kb/diagnose/tickets/16/suppress" -H "Content-Type: application/json" -d '{"hours":24}' -H "X-Auth-Token: $token"

# 导出告警快照（仅空间 ADMIN / 平台管理员）
curl.exe -s "http://127.0.0.1:18180/api/kb/diagnose/tickets/export?spaceId=kb-alice" -H "X-Auth-Token: $token" -o alarm-tickets.csv

# 发布/复原 Nacos 配置（v1 API）
curl.exe -s -X POST "http://127.0.0.1:18848/nacos/v1/cs/configs" --data-urlencode "dataId=rag-gateway.yaml" --data-urlencode "group=DEFAULT_GROUP" --data-urlencode "type=yaml" --data-urlencode "content@rag-gateway.yaml"
```

### 29.5 回滚

1. `rag.diagnose.enabled=false` → 调度与手动触发停止（`/run` 503 code=2023），检索/缓存/实验/评估/反馈零影响；
2. `rag.alarm.push.enabled=false` → 只停外发，工单继续生成；
3. Nacos 恢复 252 字节基线（`rag-gateway.yaml` 无 `rag.diagnose` / `rag.alarm` 段时全部回默认，默认 enabled=false）；
4. 代码回滚 `git revert <P25 commit>` → 回 `3ed3d0e`；`rag_alarm_ticket` 空表可保留；
5. 数据清理：先导出再 `DELETE FROM rag_alarm_ticket;`，不影响样本/会话/审计表。

## 30. P26 双编排引擎配置（`rag.agent.engine-mode`，2026-11-24）

### 30.1 配置键

| 键 | 默认 | 热刷新 | 说明 |
|---|---|---|---|
| `rag.agent.engine-mode` | `spring-ai-alibaba` | ✅ | `spring-ai-alibaba`=SpringAI Alibaba ReactAgent 主线；`self-built`=自研状态机 |
| `rag.agent.spring-ai.enabled` | `true` | ✅ | 主线总开关；`false` 时全部流量走自研（软回滚） |
| `rag.agent.spring-ai.fallback-enabled` | `true` | ✅ | 主线异常时自动回退自研；`false` 时显式报错 |
| `rag.agent.spring-ai.tools-enabled` | `true` | ✅ | 是否向模型暴露工具 |
| `rag.agent.spring-ai.summary-max-chars` | `2000` | ✅ | 子代理摘要进主上下文的最大字符数 |
| `rag.agent.spring-ai.stream-timeout-seconds` | `120` | ✅ | 流式推理超时（秒） |

`engine-mode` 容忍别名：`self-built/selfbuilt/self/state-machine/legacy/main-agent` → 自研；
`spring-ai-alibaba/springai-alibaba/spring-ai/springai/alibaba/react-agent` → 主线；未知值按主线处理并 WARN。

### 30.2 发布与切换（PowerShell）

```powershell
$nacos = 'http://127.0.0.1:18848/nacos/v1/cs/configs'
$dataId = 'rag-gateway.yaml'; $group = 'DEFAULT_GROUP'

# 切自研（无需重启，下一请求生效）
Invoke-WebRequest -Uri $nacos -Method Post -Body @{
  dataId = $dataId; group = $group; content = "rag.agent.engine-mode: self-built`n"
} | Select-Object StatusCode, Content

# 切回主线
Invoke-WebRequest -Uri $nacos -Method Post -Body @{
  dataId = $dataId; group = $group; content = "rag.agent.engine-mode: spring-ai-alibaba`n"
} | Select-Object StatusCode, Content

# 查看当前内容（不存在时返回 200 + 空 body）
Invoke-WebRequest -Uri ($nacos + '?dataId=' + $dataId + '&group=' + $group) | Select-Object -Expand Content

# 删除本次新增的 dataId（恢复「无该配置」的基线）
Invoke-WebRequest -Uri ($nacos + '?dataId=' + $dataId + '&group=' + $group) -Method Delete | Select-Object StatusCode
```

> 注意：`curl.exe` 把整段 content 拼进 URL query 时容易失败（HTTP 000），发布请用 `Invoke-WebRequest -Body @{...}`
> 或 `curl --data-urlencode`；另外 `Invoke-WebRequest` 在 PowerShell 5.1 建议加 `-UseBasicParsing`。

### 30.3 生效判据

1. 响应 `data.agentSteps` 首位出现 `ENGINE` 事件：`{"engine":"self-built|spring-ai-alibaba","fallback":false,"mode":"…"}`；
2. 网关进程 pid 不变（热刷新，不重启）；
3. 日志出现 `Refresh keys changed: [rag.agent.engine-mode]`，无 `[AgentFacade] SpringAI 失败，自动回退自研引擎`；
4. `GET /internal/agent/engine`（`X-Internal-Token: rag-internal-2026`）返回 `mode/activeEngine/springAiEnabled/fallbackEnabled/springAiAvailable/metrics`；
5. 自研模式下 `steps` 含 `DECISION/SUB_AGENT/ANSWER(mode=agent)`；主线模式 `ANSWER` 为 `mode=spring-ai, tools=N`。

### 30.4 双引擎回归脚本

```powershell
# 自研引擎：热切换 + 引擎断言 + P25 诊断链路 + e2e-demo 全链路（11 项）
pwsh -NoProfile -ExecutionPolicy Bypass -File scripts\e2e-agent-engine.ps1 -Engine self-built

# 主线引擎（同上）
pwsh -NoProfile -ExecutionPolicy Bypass -File scripts\e2e-agent-engine.ps1 -Engine spring-ai-alibaba

# 只跑引擎/接口/诊断快检，不跑 e2e-demo
pwsh -File scripts\e2e-agent-engine.ps1 -Engine spring-ai-alibaba -SkipDemo
```

脚本会在开始时读取 `rag-gateway.yaml` 原内容，结束时原样回写；原本不存在则删除本次创建的 dataId，保证 Nacos 基线不被污染。

### 30.5 回滚

1. 软回滚：`rag.agent.engine-mode=self-built`（免重启）；
2. 总开关：`rag.agent.spring-ai.enabled=false`（主线禁用）；
3. 代码回滚：`git revert <P26 commit>` → 回 P25 `f8999a1`；
4. 数据清理：`rag_agent_snapshot` 先导出再 `DROP TABLE`，不影响 `sessions/chat_messages/approvals/rag_alarm_ticket`。

## 31. P27 双引擎可观测指标开关（`rag.agent.metrics.*`，2026-11-25）

> 指标字典、PromQL、看板与告警手册见 [docs/observability/agent-metrics.md](observability/agent-metrics.md)。

### 31.1 配置键（10 个，全部 Nacos 热刷新，前缀 `rag.agent.metrics.`）

| 键 | 默认 | 说明 |
|---|---|---|
| `enabled` | `true` | 总开关；`false` 时切面直接放行，零 meter / 零窗口 / 零 MDC，评估器与 webhook 同时短路 |
| `alert-enabled` | `true` | 内置告警评估器开关（可只观测不告警） |
| `window-seconds` | `300` | 内存滑动窗口（≥30），用于错误率/P95 评估 |
| `min-samples` | `5` | 评估样本下限，低于不开单 |
| `error-rate-threshold` | `0.2` | 错误率阈值（0–1） |
| `p95-threshold-ms` | `5000` | P95 阈值（毫秒） |
| `evaluate-interval-ms` | `30000` | 评估周期（≥5000，同时作为 `@Scheduled` fixedDelay 占位） |
| `initial-delay-ms` | `20000` | 首次评估延迟 |
| `alert-cooldown-seconds` | `300` | 同 `engine|rule` 开单冷却 |
| `dashboard-url` | `/grafana/d/rag-agent-dual-engine` | 写入工单 links 与告警 detail |

### 31.2 灰度关闭 / 恢复（免重启）

```powershell
$body = @{
  dataId  = "rag-gateway.yaml"
  group   = "DEFAULT_GROUP"
  content = @"
rag:
  agent:
    metrics:
      enabled: false
"@
}
Invoke-WebRequest -Uri "http://127.0.0.1:8848/nacos/v1/cs/configs" -Method Post -UseBasicParsing -Body $body
```

- 生效判据：下一请求起 `rag_agent_run_total` 等计数停止增长（`/actuator/prometheus`），且不再新增 `AGENT_*` 工单；
- 恢复：发布 `enabled: true`（下一请求即恢复采集，无需重启）；
- 注意：Nacos **删除 dataId** 不会让运行进程回退默认值，必须显式发布 `true`（与 §30 `engine-mode` 同坑）。

### 31.3 三服务（分布式）模式

- gateway 进程与独立 agent 进程**各自**暴露 `/actuator/prometheus`（18180 / 18181），指标标签 `application` 区分；
- 默认只抓 gateway（聚合进程含全部 Agent Bean，Demo 与 local 模式即此形态）；
- 分布式模式启用 `deploy/observability/prometheus/prometheus.yml` 中被注释的 `rag-agent` job（18181）；
- Nacos 中 `rag-gateway.yaml` 与 `rag-agent.yaml` 都可下发 `rag.agent.metrics.*`，两进程各自热生效。

### 31.4 验证与回滚

```powershell
# 指标导出（门禁①）
curl.exe -s http://127.0.0.1:18180/actuator/prometheus | Select-String "rag_agent_run_total"
# 运行时状态（开关/阈值/窗口/双引擎桶）
curl.exe -s http://127.0.0.1:18180/internal/agent/metrics -H "X-Internal-Token: rag-internal-2026"
```

回滚顺序：`enabled=false`（软） → `alert-enabled=false`（仅停告警） → 回滚 `management` 暴露配置 → `git revert <P27 commit>`。

## 32. P28 多模型路由配置（`rag.model.route.*`，2026-11-26）

> 完整设计见 [`docs/model-pool-and-routing.md`](model-pool-and-routing.md) 与 [`docs/adr/ADR-20-model-pool-routing.md`](adr/ADR-20-model-pool-routing.md)。网关进程发布到 `rag-gateway.yaml`（dataId 同名，group `DEFAULT_GROUP`）；agent 独立进程可发布到 `rag-agent.yaml`。

### 32.1 键清单（全部热刷新，`ModelRouteSettings` 每秒重绑 + 1s 缓存）

| 键 | 默认 | 说明 |
|---|---|---|
| `rag.model.route.enabled` | `true` | 总开关；false = 直连原单模型（软回滚） |
| `rag.model.route.health-interval-seconds` | `30` | 健康探测周期，下限 5s |
| `rag.model.route.breaker.failure-threshold` | `3` | 连续失败阈值 |
| `rag.model.route.breaker.failure-rate-threshold` | `0.5` | 滑动窗口失败率阈值 |
| `rag.model.route.breaker.window-size` | `10` | 窗口样本数 |
| `rag.model.route.breaker.open-seconds` | `30` | 熔断保持时长 |
| `rag.model.route.breaker.half-open-probes` | `2` | 半开连续成功次数 |
| `rag.model.route.breaker.timeout-ms` | `60000` | 慢调用判失败阈值 + HTTP 读超时 |
| `rag.model.route.pools.<engine>[].*` | 空 | 模型端点：`id/provider/base-url/api-key/model/weight/priority/timeout-seconds/temperature/health-check` |
| `rag.model.route.sticky[].*` | 空 | 标签路由：`name/model-id/user-ids/session-ids/spaces` |

引擎键固定为 `spring-ai-alibaba` 与 `self-built`，两侧模型池完全独立（含熔断状态）。

### 32.2 发布样例

```powershell
$yaml = @'
rag:
  model:
    route:
      enabled: true
      health-interval-seconds: 30
      pools:
        spring-ai-alibaba:
          - { id: sa-main, provider: ollama, base-url: 'http://127.0.0.1:11434/v1', model: 'qwen3-4b:latest', weight: 70, priority: 0 }
          - { id: sa-backup, provider: ollama, base-url: 'http://127.0.0.1:11434/v1', model: 'qwen3-4b:latest', weight: 30, priority: 1 }
        self-built:
          - { id: sb-main, provider: ollama, base-url: 'http://127.0.0.1:11434/v1', model: 'qwen3-4b:latest', weight: 100, priority: 0 }
'@
Invoke-WebRequest -UseBasicParsing -Method POST 'http://127.0.0.1:18848/nacos/v1/cs/configs' `
  -Body @{ dataId='rag-gateway.yaml'; group='DEFAULT_GROUP'; type='yaml'; content=$yaml }
```

> 发布时 body 必须整份文档（Nacos 覆盖式写入），不要把 `rag.agent.metrics.*` 等其他键丢掉。

### 32.3 生效判据

```powershell
$h=@{'X-Internal-Token'='rag-internal-2026'}
(Invoke-RestMethod 'http://127.0.0.1:18180/internal/model-pool/list' -Headers $h).pools | ConvertTo-Json -Depth 5
curl.exe -s http://127.0.0.1:18180/actuator/prometheus | Select-String 'rag_model_'
```

- 池列表出现新模型、`health`/`weight` 与配置一致 → 已生效（实测新增模型 1466ms）；
- 关闭 `enabled` 后日志 `mdl=` 为空、`rag_model_route_total` 停增，业务答复正常。

### 32.4 与 Sentinel / P22 A-B 的关系

顺序：A/B 染色（`rag.retrieval.experiment.*`）→ 模型路由（`rag.model.route.*`）→ 模型调用；Sentinel 在网关 HTTP 层限流，三者互不改写配置。

### 32.5 回滚

`rag.model.route.enabled=false`（4s 生效）→ 清空 `pools` → `git revert <P28 commit>`；观测侧删除 Prometheus `rag-model-pool` 组与 Grafana 4 个面板。

---

## 33. P29 难例挖掘与检索数据闭环配置（`rag.mining.*`，22 键，全部热刷新，2026-11-26）

### 33.1 键位表

| 键 | 默认 | 说明 |
|---|---|---|
| `rag.mining.enabled` | `true` | 总开关；false = 停止调度/手动挖掘，报表与存量标签仍可读（软回滚） |
| `rag.mining.window-hours` | `24` | 挖掘窗口（按样本 `created_at`），clamp 1–720 |
| `rag.mining.max-samples` | `5000` | 单次挖掘/导出最大样本数，clamp 1–50000 |
| `rag.mining.min-query-length` | `2` | 清洗：query 最小长度 |
| `rag.mining.max-query-length` | `500` | 清洗：query 最大长度 |
| `rag.mining.low-score-threshold` | `3.0` | `LOW_SCORE` 三维均分阈值，clamp 1–5 |
| `rag.mining.min-recall-chunks` | `3` | `ZERO_RECALL` 原始召回片数下限，clamp 0–50 |
| `rag.mining.ab-divergence-delta` | `0.2` | A/B 分组均分差阈值（归一后），clamp 0.01–1 |
| `rag.mining.ab-min-group-size` | `5` | A/B 分组最小样本数，clamp 2–1000 |
| `rag.mining.auto-mine-enabled` | `true` | 定时扫描总开关 |
| `rag.mining.auto-mine-interval-minutes` | `60` | 自动挖掘间隔（内存节流；重启后先跑一次） |
| `rag.mining.reindex-enabled` | `true` | 重索引触发开关；false = 只标记难例 |
| `rag.mining.bad-rate-threshold` | `0.3` | 坏样本率阈值（0–1） |
| `rag.mining.min-hard-cases` | `5` | 难例绝对数下限 |
| `rag.mining.min-samples` | `10` | 触发所需最小样本数 |
| `rag.mining.cooldown-hours` | `24` | 任务终态后冷却期 |
| `rag.mining.max-docs` | `50` | 单次重索引最大文档数 |
| `rag.mining.export-enabled` | `true` | 数据集导出开关；false 时导出返回 1001 |
| `rag.mining.export-max-rows` | `5000` | 单次导出行数上限（JSONL 与 CSV 都生效） |
| `rag.mining.export-system-prompt` | 企业问答助手提示词 | SFT JSONL 的 system 消息 |
| `rag.mining.audit-enabled` | `true` | 审计开关（tool_name=`kb-mining`） |
| `rag.mining.metrics-enabled` | `true` | 指标开关 |

> 阈值在 `MiningProperties.effectiveXxx()` 内做区间收敛，Nacos 误配不会把批处理拖垮。

### 33.2 发布样例（追加到 `rag-gateway.yaml`，覆盖式写入，勿丢其他键）

```powershell
$yaml = @'
rag:
  mining:
    enabled: true
    window-hours: 24
    auto-mine-interval-minutes: 60
    reindex-enabled: true
    reindex-bad-rate-threshold: 0.3
    reindex-min-hard-cases: 5
    reindex-min-samples: 10
    reindex-cooldown-hours: 24
    export-enabled: true
    export-max-rows: 5000
'@
Invoke-WebRequest -UseBasicParsing -Method POST 'http://127.0.0.1:18848/nacos/v1/cs/configs' `
  -Body @{ dataId='rag-gateway.yaml'; group='DEFAULT_GROUP'; type='yaml'; content=$yaml }
```

### 33.3 生效判据

```powershell
$t=(Invoke-RestMethod -Method Post 'http://127.0.0.1:18180/api/auth/login' -ContentType 'application/json' `
  -Body (@{userId='alice';password='rag123456'}|ConvertTo-Json)).data.token
$h=@{'X-Auth-Token'=$t;'X-Device-Fingerprint'='ops'}
Invoke-RestMethod 'http://127.0.0.1:18180/api/kb/mining/status?kbId=kb-alice' -Headers $h | ConvertTo-Json -Depth 4
Invoke-RestMethod 'http://127.0.0.1:18180/api/kb/mining/report?kbId=kb-alice' -Headers $h | ConvertTo-Json -Depth 5
```

- 改 `auto-mine-interval-minutes` 后 `/status` 立即返回新值（实测 60→1，gateway pid 不变）；
- `enabled=false` → `/status.enabled=false`，`POST /run` 返回 `code=9999`，`/report` 仍 `code=0`；
- `reindex-enabled=false` → `/reindex/trigger` 返回 `status=DISABLED`；
- `low-score-threshold=1.5` → `/report.byType.LOW_SCORE` 由 8 降为 3，恢复 3.0 后回 8。

### 33.4 运维命令

```powershell
# 手工挖掘（ADMIN）
Invoke-RestMethod -Method Post 'http://127.0.0.1:18180/api/kb/mining/run' -Headers $h -ContentType 'application/json' -Body (@{kbId='kb-alice'}|ConvertTo-Json)
# 导出 SFT JSONL / CSV（文件头带批次与 SHA-256）
Invoke-WebRequest 'http://127.0.0.1:18180/api/kb/mining/export?kbId=kb-alice&format=jsonl' -Headers $h -OutFile '.\mining.jsonl'
Invoke-WebRequest 'http://127.0.0.1:18180/api/kb/mining/export?kbId=kb-alice&format=csv' -Headers $h -OutFile '.\mining.csv'
# 触发/查看/撤销重索引
Invoke-RestMethod -Method Post 'http://127.0.0.1:18180/api/kb/mining/reindex/trigger' -Headers $h -ContentType 'application/json' -Body (@{kbId='kb-alice'}|ConvertTo-Json)
Invoke-RestMethod 'http://127.0.0.1:18180/api/kb/mining/reindex/tasks?kbId=kb-alice' -Headers $h | ConvertTo-Json -Depth 5
Invoke-RestMethod -Method Post 'http://127.0.0.1:18180/api/kb/mining/reindex/3/cancel' -Headers $h -ContentType 'application/json' -Body (@{kbId='kb-alice';reason='ops'}|ConvertTo-Json)
```

### 33.5 回滚

`rag.mining.enabled=false`（免重启）→ `reindex-enabled=false`（只标记不重建）→ `git revert <P29 commit>`；数据侧可清空 `rag_reindex_task` 与三列挖掘标签，不动样本本体。

## 34. P30 多租户隔离 / 脱敏 / 配额配置（`rag.tenant.*`，11 键，全部热刷新，2026-11-26）

### 34.1 键位表

| 键 | 默认 | 说明 |
|---|---|---|
| `rag.tenant.enabled` | `true` | 租户隔离总闸；false = 解析器统一回退 `tenant-default`，`TenantGuard` 放行（软回滚） |
| `rag.tenant.default-tenant` | `tenant-default` | 存量数据归属租户；老 token 无 tenantId 时回退到此值 |
| `rag.tenant.grayscale-tenants` | `[]` | 灰度名单；非空时仅名单内租户启用 P30 隔离/配额/脱敏管控 |
| `rag.tenant.desensitize.enabled` | `true` | 全局脱敏开关 |
| `rag.tenant.desensitize.disabled-tenants` | `[]` | 按租户关闭脱敏 |
| `rag.tenant.desensitize.custom-patterns` | `[]` | 自定义脱敏正则，命中整体替换 `***`；非法正则跳过 |
| `rag.tenant.quota.doc-limit` | `1000` | 文档总量兜底（`rag_tenant.doc_limit` 为空/0 时生效） |
| `rag.tenant.quota.chunk-limit` | `100000` | 分片总量兜底 |
| `rag.tenant.quota.session-limit` | `10000` | 会话总量兜底 |
| `rag.tenant.quota.export-daily-limit` | `200` | 每日导出次数兜底 |
| `rag.tenant.quota.model-daily-limit` | `100000` | 每日模型调用次数兜底 |
| `rag.tenant.quota.alert-ratio` | `0.8` | 达到该比例生成/合并 P25 配额工单 |

> 实际阈值优先取 `rag_tenant` 表列值（`/api/tenant/quota` 可改）；表列为空或 `<=0` 才回退 Nacos 兜底值。

### 34.2 发布样例（追加到 `rag-gateway.yaml`，覆盖式写入，勿丢其他键）

```powershell
$yaml = @'
rag:
  tenant:
    enabled: true
    default-tenant: tenant-default
    grayscale-tenants: []
    desensitize:
      enabled: true
      disabled-tenants: []
      custom-patterns:
        - 'EMP-\d{4}'
    quota:
      doc-limit: 1000
      chunk-limit: 100000
      session-limit: 10000
      export-daily-limit: 200
      model-daily-limit: 100000
      alert-ratio: 0.8
'@
Invoke-WebRequest -UseBasicParsing -Method POST 'http://127.0.0.1:18848/nacos/v1/cs/configs' `
  -Body @{ dataId='rag-gateway.yaml'; group='DEFAULT_GROUP'; type='yaml'; content=$yaml }
```

### 34.3 生效判据

```powershell
$t=(Invoke-RestMethod -Method Post 'http://127.0.0.1:18180/api/auth/login' -ContentType 'application/json' `
  -Body (@{userId='alice';password='rag123456'}|ConvertTo-Json)).data.token
$h=@{'X-Auth-Token'=$t;'X-Device-Fingerprint'='ops'}
Invoke-RestMethod 'http://127.0.0.1:18180/api/tenant/list' -Headers $h | ConvertTo-Json -Depth 5
Invoke-RestMethod 'http://127.0.0.1:18180/api/tenant/overview' -Headers $h | ConvertTo-Json -Depth 5
```

- 改 `desensitize.enabled=false` → 同一手机号在 SSE/日志/导出中不再掩码（下一请求生效，pid 不变）；
- 改 `grayscale-tenants=[tenant-default]` → `tenant-b` 用户不再启用 P30 管控（回退空间权限）；
- 改 `custom-patterns` → 日志出现 `[tenant] 脱敏自定义规则加载完成 source=refresh rules=N`；
- 改 `quota.export-daily-limit` → 只对 `rag_tenant.export_daily_limit` 为空/0 的租户生效，其余用 `/api/tenant/quota` 改表。

### 34.4 运维命令

```powershell
# 租户列表 + 配额使用率（平台超管）
Invoke-RestMethod 'http://127.0.0.1:18180/api/tenant/list' -Headers $h | ConvertTo-Json -Depth 5
# 调整 tenant-b 配额（写 rag_tenant，立即生效）
Invoke-RestMethod -Method Post 'http://127.0.0.1:18180/api/tenant/quota' -Headers $h -ContentType 'application/json' `
  -Body (@{tenantId='tenant-b';docLimit=5;exportDailyLimit=2;modelDailyLimit=10}|ConvertTo-Json)
# 全局审计 / 导出
Invoke-RestMethod 'http://127.0.0.1:18180/api/audit/global?tenantId=tenant-b&limit=20' -Headers $h | ConvertTo-Json -Depth 5
Invoke-WebRequest 'http://127.0.0.1:18180/api/audit/export?tenantId=tenant-b' -Headers $h -OutFile '.\audit.csv'
```

### 34.5 回滚

`rag.tenant.enabled=false`（免重启，回退空间权限）→ `rag.tenant.desensitize.enabled=false`（仅关脱敏）→ `git revert <P30 commit>`；数据侧 `tenant_id` 列与 `rag_tenant` 表保留不删，重新开启可继续使用。



## 35. P31 SLO 管控 / 快慢池 / 热点熔断 / 慢采样配置（`rag.slo.*`，2026-11-26）

### 35.1 键位表

| 键 | 默认 | 说明 |
|---|---|---|
| `rag.slo.enabled` | `true` | 总闸；false = 不拦截、不进池、不采样、不告警，回到 P30 基线（软回滚） |
| `rag.slo.window-seconds` | `60` | 滑动统计窗口（P95/P99/错误率/慢占比） |
| `rag.slo.slow-threshold-ms` | `800` | 全局慢请求阈值（毫秒） |
| `rag.slo.min-samples` | `5` | 窗口内最少样本数，不足不判违规 |
| `rag.slo.alert-enabled` | `true` | 是否生成 `SLO_*` 工单 |
| `rag.slo.alert-cooldown-seconds` | `60` | 同维度同规则告警冷却 |
| `rag.slo.slow-ratio-threshold` | `0.3` | 慢请求占比告警阈值（0~1） |
| `rag.slo.dashboard-url` | `/index.html#slo` | 工单详情引用的大盘地址 |
| `rag.slo.evaluate-interval-ms` | `15000` | 网关内告警评估间隔（改后需重启） |
| `rag.slo.initial-delay-ms` | `20000` | 首次评估延迟 |
| `rag.slo.defaults.p95-ms` | `3000` | 基础 P95 阈值 |
| `rag.slo.defaults.p99-ms` | `6000` | 基础 P99 阈值 |
| `rag.slo.defaults.error-rate` | `0.2` | 基础错误率阈值 |
| `rag.slo.defaults.qps` | `200` | 基础单租户 QPS 上限 |
| `rag.slo.defaults.slow-ms` | `800` | 基础慢阈值 |
| `rag.slo.engines.<engine>` | 空 | 引擎维度覆盖（`spring-ai-alibaba` / `self-built`） |
| `rag.slo.tenants.<tenantId>` | 空 | 租户维度覆盖 |
| `rag.slo.kbs.<kbId>` | 空 | 空间维度覆盖 |
| `rag.slo.models.<modelId>` | 空 | 模型维度覆盖（P28 路由模型 ID） |
| `rag.slo.pool.enabled` | `true` | 快慢池隔离开关 |
| `rag.slo.pool.normal-concurrency` | `32` | 正常池并发度（热调整） |
| `rag.slo.pool.slow-concurrency` | `4` | 慢池并发度（热调整） |
| `rag.slo.pool.queue-capacity` | `200` | 每池排队上限（热调整） |
| `rag.slo.pool.keep-alive-seconds` | `60` | 空闲线程回收 |
| `rag.slo.pool.timeout-ms` | `120000` | 单请求池内最长等待 |
| `rag.slo.hotkey.enabled` | `true` | 热点检测开关 |
| `rag.slo.hotkey.threshold` | `20` | 窗口内触发次数阈值 |
| `rag.slo.hotkey.window-seconds` | `60` | 本地热点窗口 |
| `rag.slo.hotkey.ttl-seconds` | `300` | 热点标记保留 |
| `rag.slo.hotkey.bypass-enabled` | `true` | 无缓存时是否直接 1014 拒绝（false=只记录不拦截） |
| `rag.slo.hotkey.bypass-ttl-seconds` | `60` | 旁路缓存 TTL |
| `rag.slo.hotkey.redis-enabled` | `true` | 是否叠加 Redis 共享计数（异常自动降级本地） |
| `rag.slo.slow-sample.enabled` | `true` | 慢查询采样开关（独立灰度） |
| `rag.slo.slow-sample.threshold-ms` | `800` | 采样阈值 |
| `rag.slo.slow-sample.max-stack-chars` | `2000` | 栈快照最大字符 |
| `rag.slo.slow-sample.queue-capacity` | `200` | 采样队列长度（满则丢弃） |
| `rag.slo.priority.enabled` | `true` | 优先级调度开关（false=全部按 2 处理） |

`engines/tenants/kbs/models` 的子键与 `defaults` 相同：`p95-ms/p99-ms/error-rate/qps/slow-ms`，只需写要覆盖的字段；合并顺序 `engine < tenant < kb < model`。

### 35.2 发布样例（追加到 `rag-gateway.yaml`，覆盖式写入，勿丢其他键）

```powershell
$yaml = @'
rag:
  slo:
    enabled: true
    window-seconds: 60
    slow-threshold-ms: 800
    min-samples: 5
    alert-enabled: true
    alert-cooldown-seconds: 60
    slow-ratio-threshold: 0.3
    defaults:
      p95-ms: 3000
      p99-ms: 6000
      error-rate: 0.2
      qps: 200
      slow-ms: 800
    engines:
      spring-ai-alibaba:
        p95-ms: 4000
    tenants:
      tenant-b:
        p95-ms: 1500
        qps: 50
    kbs:
      "1":
        p95-ms: 2000
    models:
      sa-main:
        p95-ms: 2500
    pool:
      enabled: true
      normal-concurrency: 32
      slow-concurrency: 4
      queue-capacity: 200
      keep-alive-seconds: 60
      timeout-ms: 120000
    hotkey:
      enabled: true
      threshold: 20
      window-seconds: 60
      ttl-seconds: 300
      bypass-enabled: true
      bypass-ttl-seconds: 60
      redis-enabled: true
    slow-sample:
      enabled: true
      threshold-ms: 800
      max-stack-chars: 2000
      queue-capacity: 200
    priority:
      enabled: true
'@
Invoke-WebRequest -UseBasicParsing -Method POST 'http://127.0.0.1:18848/nacos/v1/cs/configs' `
  -Body @{ dataId='rag-gateway.yaml'; group='DEFAULT_GROUP'; type='yaml'; content=$yaml }
```

### 35.3 生效判据

```powershell
$t=(Invoke-RestMethod -Method Post 'http://127.0.0.1:18180/api/auth/login' -ContentType 'application/json' `
  -Body (@{userId='alice';password='rag123456'}|ConvertTo-Json)).data.token
$h=@{'X-Auth-Token'=$t;'X-Device-Fingerprint'='ops'}
Invoke-RestMethod 'http://127.0.0.1:18180/api/slo/rules' -Headers $h | ConvertTo-Json -Depth 6
Invoke-RestMethod 'http://127.0.0.1:18180/api/slo/overview' -Headers $h | ConvertTo-Json -Depth 6
```

- 改任意 `rag.slo.*` → 日志出现 `[slo] 配置热刷新完成`，`/api/slo/rules` 立即返回新值，进程 pid 不变；
- 改 `enabled=false` → 响应不再带 `X-Slo-Pool` 等头，`/api/slo/overview` 中 `enabled=false`，业务行为回到 P30；
- 改 `hotkey.threshold` → 下一次请求即按新阈值判定（无需重启）；
- 改 `pool.normal-concurrency` → `/api/slo/pool` 的 `concurrency` 立即变化。

### 35.4 运维命令

```powershell
# 大盘 / 慢查询 / 回放 / 热点 / 线程池
Invoke-RestMethod 'http://127.0.0.1:18180/api/slo/overview' -Headers $h | ConvertTo-Json -Depth 8
Invoke-RestMethod 'http://127.0.0.1:18180/api/slo/slow-query/list?limit=20' -Headers $h | ConvertTo-Json -Depth 6
Invoke-RestMethod -Method Post 'http://127.0.0.1:18180/api/slo/slow-query/replay' -Headers $h `
  -ContentType 'application/json' -Body (@{id=1}|ConvertTo-Json)
Invoke-RestMethod 'http://127.0.0.1:18180/api/slo/hotkey/list' -Headers $h | ConvertTo-Json -Depth 6
Invoke-RestMethod 'http://127.0.0.1:18180/api/slo/pool' -Headers $h | ConvertTo-Json -Depth 6
# Prometheus 规则重载与查询
Invoke-RestMethod -Method Post 'http://127.0.0.1:19090/-/reload'
Invoke-RestMethod 'http://127.0.0.1:19090/api/v1/query?query=rag_slo_breach_total' | ConvertTo-Json -Depth 6
```

### 35.5 回滚

`rag.slo.enabled=false`（免重启，完全回退）→ 局部 `hotkey.enabled=false` / `slow-sample.enabled=false` / `priority.enabled=false` / `pool.enabled=false` → `git revert <P31 commit>`；数据侧 `rag_slow_query_sample` 可直接 `TRUNCATE`，不影响业务表。
