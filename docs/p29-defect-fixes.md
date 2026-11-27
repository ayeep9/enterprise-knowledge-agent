# P29：T01 生产验证缺陷闭环修复（D1/D2/D3/D4/D5/D6/D8/D9）

> 基线 `4f3c7d3`，分支 `feature/springai-alibaba-agent-main`，`main` 未改动。
> 本文只记录 T01 实机验证检出的 8 项缺陷的修复口径、开关与已知边界；双引擎 ReAct、模型熔断、Nacos `rag-gateway.yaml` 缺失仍属未验证项，不在本次范围。

## 一、缺陷与修复对照

| 编号 | 缺陷 | 修复 | 提交 |
| --- | --- | --- | --- |
| D1 | compose 置 `SEATA_ENABLED=true` 但未编排 Seata，grouplist 硬编码 `127.0.0.1:18091`，gateway CrashLoop | Seata 开关化；`SeataEnvironmentPostProcessor` 在容器刷新前校验 TC，不可达直接拒绝启动；关闭时零连接 | `818a1d5` |
| D2 | `init.sql` 预建 V12/V16 的列与索引，Flyway ALTER 不可重入，全新卷首启 Duplicate column | 删除 init.sql 中重复列/索引；V12/V16 改为 `information_schema` 判空 + 动态 DDL，重复执行安全 | `5abbe81` |
| D3 | 启动自检硬编码 MinIO `localhost:19000`、RabbitMQ `127.0.0.1:25672`，忽略 compose 注入 | 自检读 `MINIO_*`、`SPRING_RABBITMQ_HOST/PORT`；AMQP 默认端口纠正为 5672 | `cb3414d` |
| D4 | 自研停机在 Tomcat graceful drain 之后执行，SSE 收不到 `finishReason=server_shutdown` | 新增 `GracefulShutdownLifecycle`（`SmartLifecycle`，phase=`Integer.MAX_VALUE`），先下发关闭帧再交 Tomcat | `24b6567` |
| D5 | compose 无 `stop_grace_period`，默认 10s SIGKILL 截断流 | gateway/agent/kb 统一 `stop_grace_period: 45s` | `1f89f6f`、`9e874a6` |
| D6 | MySQL 断连后 readiness 被 Hikari 阻塞 >50s | 探测加 Future 超时预算（默认 2500ms）+ 独立 daemon 线程；Hikari connection-timeout 2s | `39bcccb` |
| D8 | prod compose 未注入 Embedding 地址，上传返回 2003 | 注入 `RAG_EMBEDDING_BASE_URL`；启动自检校验空地址（默认告警，可配置阻断） | `8fe32db` |
| D9 | 未知路由落入 500/9999 | `NoResourceFoundException` → HTTP 404 + code 4040 | `35697c2` |

## 二、配置开关（均可环境变量/Nacos 覆盖）

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `SEATA_ENABLED` | `false` | 开启时必须提供 `SEATA_GROUPLIST`，启动前 TCP 校验 TC |
| `SEATA_GROUPLIST` | `127.0.0.1:18091` | 仅 `SEATA_ENABLED=true` 时生效 |
| `MINIO_ENDPOINT` / `MINIO_ACCESS_KEY` / `MINIO_SECRET_KEY` | 本地契约值 | 自检与对象操作共用 |
| `SPRING_RABBITMQ_HOST` / `SPRING_RABBITMQ_PORT` | `localhost` / `5672` | 自检优先读这两项 |
| `RAG_EMBEDDING_BASE_URL` | `http://localhost:11434/v1` | prod compose 默认 `http://host.docker.internal:11434/v1` |
| `RAG_DEPLOY_FAIL_ON_EMBEDDING_MISSING` | `false` | true 时 Embedding 地址为空直接拒绝启动 |
| `RAG_DEPLOY_PROBE_TOTAL_TIMEOUT_MS` | `2500` | readiness 依赖探测总预算 |
| `RAG_DEPLOY_DRAIN_TIMEOUT` | `30` | 自研 drain 窗口，与 `stop_grace_period` 45s 联动 |

旧行为回退：`SEATA_ENABLED=false` 即完全跳过 Seata；自检地址不注入时回退本地默认值；`RAG_DEPLOY_FAIL_ON_EMBEDDING_MISSING=false` 时仅告警。

## 三、Flyway 存量库注意事项

V12/V16 内容已变更，**任何已成功应用旧版 V12/V16 的存量库**（dev/gray）升级后会出现 checksum mismatch。处理方式二选一：

1. 一次性执行 `flyway repair`（推荐，保留数据）；
2. 重建该库后重新迁移。

不要用 `validate-on-migrate=false` 掩盖。prod 全新卷在旧版本因 init.sql 预建列会在 V12 直接失败，不会留下旧校验和，无需 repair。

## 四、验证结论（单点冒烟，非全量 T01 复测）

- D1：默认关闭时 gateway healthy、自检 8 项 UP；`SEATA_ENABLED=true` + 不可达 grouplist 时 4.1s 内 exit=1。
- D2：全新库导入 init.sql 后 V1–V18 全过，V12/V16 重复执行 2 次无报错，8 列/索引齐全。
- D3：仅依赖 compose 注入，自检 8 项 UP（mysql/redis/milvus/minio/rabbitmq/nacos/flyway/config）。
- D4：SSE 在途时 `docker stop`，客户端 1.3s 收到 `finishReason=server_shutdown`，drain 6 步全跑。
- D5：`docker stop -t 45` 无在途流时 exit=143、2.3s 完成，无 SIGKILL。
- D6：停 MySQL 后 readiness 4.58s 内 503 DOWN，恢复后 200。
- D8：`/api/kb/import/upload` 成功，bge-m3 完成 1 个 chunk 向量化。
- D9：`GET /api/tenants/overview` → 404 `{"code":4040}`。

完整原始日志与证据留存于仓库外的 `t01-validation/` 目录，不纳入 Git。
