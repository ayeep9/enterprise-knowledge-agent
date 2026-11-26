# P30 阶段性交接（多租户隔离 + 全链路脱敏 + 配额 + 审计总览）

> 状态：**已完成（门禁①–⑦全绿、单测 1138、双引擎 E2E 各 10/10、e2e-demo 10/10），已提交并推送**。
> 分支：`feature/springai-alibaba-agent-main`（基线 `41c7f08`，P30 提交 `3004341`）｜`main`：`b65c475` 未动
> 记录时间：2026-11-26 23:00（Asia/Shanghai）｜本文件保留作 P30 交接存档，最新结论见 `docs/multi-tenant-isolation.md` 第 13 节

---

## 1. 现在处于什么状态

| 项 | 状态 |
|---|---|
| 代码 | 已完成（隔离 / 脱敏 / 配额 / 审计 / 指标 / V17 / 单测 / 文档） |
| 编译 | `mvn -B -o -DskipTests package` → **EXIT=0**（8 模块 SUCCESS，jar 已是最新代码） |
| 单测 | `mvn -B -o test` → **BUILD SUCCESS，1138 全绿**（common 76 / ai-bridge 85 / agent-toolkit 146 / rag-service 189 / rag-kb 377 / agent-service 125 / gateway 140；基线 1088 + 新增 50） |
| 运行态门禁①–⑦ | **已执行并全部通过**，证据见 `docs/multi-tenant-isolation.md` 第 13 节 |
| 双引擎 E2E | `e2e-agent-engine.ps1 -SkipDemo` 各 10/10；`e2e-demo.ps1` 10/10 |
| Git | P30 提交已 push 到 `origin/feature/springai-alibaba-agent-main` |
| gateway 进程 | 运行中（单进程 local，18180，pid 2708） |
| Ollama | 运行中（bge-m3 1024 维，供 RAG 用） |
| Nacos | 18848 可达，`rag-gateway.yaml` 已含 `rag.tenant.*`（enabled=true、disabled-tenants=[]、默认配额） |

## 2. 数据库当前状态（已不可回退到 V16）

V17 已在 `rag_agent` 库执行成功（日志：`Migrating schema "rag_agent" to version "17 - multi tenant isolation"`）：

- 25 张业务表已加 `tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default'` + 每表 `idx_<table>_tenant`；
- 新表 `rag_tenant`（2 行：`tenant-default` 1000/100000/10000/200/100000、`tenant-b` 500/50000/5000/100/50000）；
- `users.tenant_role`：alice=`PLATFORM_ADMIN`、bob=`MEMBER`（均 tenant-default），carol=`TENANT_ADMIN`/tenant-b（由 `DataSeeder` 幂等创建，密码 `rag123456`）。

> 关掉 `rag.tenant.enabled=false` 即行为回退到 P29（单租户），**不要**执行 `flyway clean` 或删列。

## 3. 已完成代码清单（按目录）

**common-core `com.rag.common.tenant`（新增包）**

| 文件 | 作用 |
|---|---|
| `TenantContext.java` | ThreadLocal（tenantId/enabled/desensitizeEnabled），`DEFAULT_TENANT="tenant-default"`，`runAs` 可嵌套 |
| `TenantIdentifierResolver.java` | Hibernate `CurrentTenantIdentifierResolver`；`enabled=false` 时统一返回默认租户（软回滚） |
| `TenantHibernateConfiguration.java` | `HibernatePropertiesCustomizer` 注册 resolver（**任何带 @TenantId 的 Spring 上下文都必须 import 它**） |
| `TenantProperties.java` | `@ConfigurationProperties("rag.tenant")`：enabled/default/grayscale/desensitize/quota |
| `TenantGuard.java` | 跨租户兜底校验（kb/会话/文档），命中即计 `rag.tenant.cross_tenant_block{source,target}` 并抛 `TENANT_FORBIDDEN(1009)`（HTTP 403） |
| `TenantHeaders.java` / `TenantHeaderFilter.java` | 内部调用透传 `X-Tenant-Id`（仅 `/internal/**` 消费） |
| `SensitiveMasker.java` | 手机/身份证/邮箱/银行卡 + 自定义正则；`reloadCustom()` 热更新；`maskObject()` 递归 |
| `MaskingMessageConverter.java` | Logback `%maskedMsg` 转换器 |
| `TenantQuotaHook.java` | rag-kb 模块解耦钩子（分片配额） |

**gateway `com.rag.gateway.tenant`（新增包）**：`TenantInterceptor`、`TenantWebConfig`、`Sensitive`(注解)、`SensitiveDesensitizeAspect`、`MaskingSseSink`、`TenantMetrics`、`TenantQuotaService`、`TenantAdminService`、`TenantController`、`GlobalAuditController`、`TenantConfigRefresher`。

**改动要点**：`UserContextFilter`（token→租户注入 + MDC）、`TokenSession`（第 7 参 tenantId）、`AuthService`（`findAnyTenantById` 跨租户登录）、`ChatService`（模型配额）、`DocController`（文档配额）、`SessionController`/`SessionService`（会话配额 + 归属校验）、`KbRbacService`（TenantGuard）、`GlobalExceptionHandler`（1009/1011→HTTP 403）、`KbMiningController`+`GlobalAuditController`（导出配额 429）、`DatasetExporter`（CSV 17 列含 tenantId + 内容脱敏）、`AlarmTicketService`（工单脱敏）、`AgentMetricsService`/`ModelRouteMetrics`/`MiningMetrics`（追加 `tenant` 标签）、`RemoteChatStreamClient`/Feign（跨服务透传租户）、25 实体 `@TenantId`、`V17__multi_tenant_isolation.sql`、`logback-spring.xml`（gateway + agent）。

**新增单测**：`common-core` 的 `SensitiveMaskerTest`(8)/`TenantContextTest`(5)/`TenantPropertiesTest`(4)/`TenantGuardTest`(4)；`gateway` 的 `TenantQuotaServiceTest`(8)/`TenantAdminServiceTest`(7)/`TenantConfigRefresherTest`(2)；`ai-bridge` 的 `SseStreamPacketMaskTest`(2)。

## 4. 已实测（P30 早期运行态，可复用作为门禁证据的一部分）

- `alice` 登录 → `GET /api/tenant/list` 200，返回 tenant-default 与 tenant-b 及各自 5 项配额；`GET /api/tenant/overview` 200 `role=PLATFORM_ADMIN scope=ALL`；
- `carol`（tenant-b / TENANT_ADMIN）：`/api/tenant/list` → 1009「需要平台超级管理员」；`/api/tenant/overview` → 200 `scope=tenant-b`；`/api/audit/global?tenantId=tenant-default` → 1009「只能查看本租户审计」；`/api/sessions` → `[]`（@TenantId 自动隔离生效）；
- 已修 bug：审计聚合 MINING 段 `operator` → `feedback_operator`（原报 `Unknown column 'operator'`）。

## 5. 待办（按顺序，恢复后直接照做）

### 5.1 启动 gateway（jar 已是最新）

```powershell
cd D:\C_Userfiles\desktop\DSH\agent\backend\gateway-service
java -jar target\gateway-service-1.0.0.jar *> ..\..\logs\p30-gateway.log
# 另开窗口
Invoke-RestMethod 'http://127.0.0.1:18180/api/health' | ConvertTo-Json -Depth 3
```

### 5.2 发布 Nacos `rag.tenant.*`（**覆盖式写入，先 GET 保留旧键**）

```powershell
$old=(Invoke-RestMethod 'http://127.0.0.1:18848/nacos/v1/cs/configs?dataId=rag-gateway.yaml&group=DEFAULT_GROUP').content
$tenant=@'
rag:
  tenant:
    enabled: true
    desensitize:
      enabled: true
    quota:
      alert-ratio: 0.8
'@
Invoke-WebRequest -UseBasicParsing -Method POST 'http://127.0.0.1:18848/nacos/v1/cs/configs' -Body @{dataId='rag-gateway.yaml';group='DEFAULT_GROUP';type='yaml';content=($old+"`n"+$tenant)}
```

### 5.3 门禁①–⑦ 取证清单

| 门禁 | 做法 | 判据 |
|---|---|---|
| ① 隔离 | carol 查 alice 的 kb/会话/样本；`GET /api/kb/space/{kb-alice}` 带 carol token | 1009/403；`/api/audit/global?tenantId=tenant-default` 1009；指标 `rag_tenant_cross_tenant_block_total` 增长 |
| ② 脱敏 | 发一条含手机号/邮箱的问答→看 SSE chunk、`logs/p30-gateway.log`、`/api/kb/mining/export` CSV、`/api/audit/export` | 全部掩码；Nacos 关 `desensitize.enabled` 后不再掩码 |
| ③ 配额 | `POST /api/tenant/quota` 把 tenant-b 的 docLimit 改 1 → carol 上传第 2 个文档 | 429 + `1010`；`rag_alarm_ticket` 出现 `TENANT_QUOTA_EXCEEDED`；改回后恢复 |
| ④ 审计大盘 | alice `/api/tenant/overview`、`/api/audit/global?from&to`；carol 同接口 | 平台看全租户、租户管理员只本租户；导出 CSV 带 SHA-256 头 |
| ⑤ 兼容 | 跑 `scripts/e2e-agent-engine.ps1 -SkipSwitch -SkipDemo` 两引擎 + `scripts/e2e-demo.ps1` | 各 10/10 / 10/10（天气可能因外网失败） |
| ⑥ 热生效 | Nacos 改 `rag.tenant.desensitize.enabled=false`、`grayscale-tenants=[tenant-default]`、`custom-patterns` | 下一请求生效、pid 不变、日志 `[tenant] 脱敏自定义规则加载完成 source=refresh rules=N` |
| ⑦ 回归 | `mvn -B -o test`（已过：1138）、双引擎 E2E | 全绿 |

### 5.4 收尾

1. `docs/multi-tenant-isolation.md` 第 13 节把 `<!--GATE_EVIDENCE-->` 替换成实测证据表；
2. `SESSION_STATE.md` 补 P30 基线与章节（**已留占位，见下**）；
3. commit：`P30:多租户顶层隔离+全链路脱敏+租户配额+全局审计总览`，push `41c7f08..<commit>` 到 origin；
4. 输出交付回执（模板见口令 m14859）。

## 6. 踩坑记录（已解决，勿重犯）

1. `EnvironmentChangeEvent` 的包是 **`org.springframework.cloud.context.environment`**，不是 `org.springframework.core.env`（编译报「找不到符号」时先查这里）。
2. Nacos `/v1/cs/configs` POST 是**整体覆盖**：必须 GET 旧内容再拼接，否则 `rag.model.route.*`、`rag.mining.*` 会被清空（运行进程不会自动回退默认值）。
3. 任何带 `@TenantId` 的 Spring 测试上下文都要 `@Import(TenantHibernateConfiguration.class)`（agent-toolkit 的 `SessionManagerH2Test`/`ToolAuditH2Test` 已加）；`agent-toolkit` 模块不依赖 common-core，**必须全量 reactor 构建**（`cd backend; mvn ...`），单模块 `-pl agent-toolkit` 会报「程序包 com.rag.common.tenant 不存在」。
4. Windows 下 jar 被运行进程锁定会导致 `mvn package` 报 `Unable to rename .jar.original`：先停 java 进程再打包。
5. MyBatis 不存在于本项目（只有 Spring Data JPA），口令里的「MyBatis 拦截器」用 **Hibernate `@TenantId` + `TenantGuard`** 等价实现，ADR-22 已记录该偏差。

## 7. 回滚

1. Nacos `rag.tenant.enabled=false`（免重启，回退空间权限）；
2. Nacos `rag.tenant.desensitize.enabled=false`（只关脱敏）；
3. `git checkout -- .`（丢弃未提交 P30 代码，回 `41c7f08` 基线，**V17 数据保留**）；
4. 若要连数据一起回：手工 `DROP TABLE rag_tenant` 并逐表 `DROP COLUMN tenant_id`（不推荐，V17 已记录）。

## 8. 关键文件索引

- 设计：`docs/adr/ADR-22-multi-tenant-isolation.md`、`docs/multi-tenant-isolation.md`
- Nacos 配置：`docs/nacos-container-guide.md` §34
- 迁移：`backend/gateway-service/src/main/resources/db/migration/V17__multi_tenant_isolation.sql`
- 测试日志：`logs/p30-test5.log`（阶段性 1128）、最终 1138 见 `docs/multi-tenant-isolation.md` 第 13 节；`logs/p30-package.log`（打包）
