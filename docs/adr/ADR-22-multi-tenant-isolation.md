# ADR-22：多租户顶层隔离、全链路脱敏、租户配额与全局审计

- 状态：已采纳（2026-11-26，P30）
- 关联：ADR-19（双编排引擎）、ADR-20（模型池）、P19（知识库 RBAC）、P25（告警工单）、P27（Agent 指标）、P28（模型路由）、P29（难例挖掘）
- 分支：`feature/springai-alibaba-agent-main`，基线 `41c7f08`

## 1. 背景

P30 之前，系统的权限维度只有「用户 / 空间」：

- 会话（`sessions` / `agent_session*`）、文档（`documents`）、分片、样本（`rag_retrieval_sample`）、审计（`agent_tool_audit`）、工单（`rag_alarm_ticket`）、重索引任务（`rag_reindex_task`）、模型路由事件（`rag_model_route_event`）等 25 张业务表**都没有租户列**；
- 鉴权链路是自研的 `UserContextFilter` + Redis token（`auth:token:{token}`），`TokenSession` 只记 `userId/deviceFingerprint/loginIp/issuedAt/ttlSeconds/pwdEpoch`；
- 数据访问全部走 Spring Data JPA（`spring-boot-starter-data-jpa`），**项目没有 MyBatis 依赖**；
- P27/P28/P29 的指标、样本、导出只有 `engine-mode`、`kbId` 等标签，没有租户维度。

P30 要求租户成为**顶层隔离主键**，并同时补齐脱敏、配额、全局审计、灰度与回滚。

## 2. 决策

| 决策点 | 选择 | 理由 |
|---|---|---|
| 隔离落点 | Hibernate 6 的 `@TenantId` + `CurrentTenantIdentifierResolver` | 项目无 MyBatis，口令中的 MyBatis 拦截器无法照做；`@TenantId` 在 SQL 生成阶段自动追加 `tenant_id`，**漏写 Repository 条件也不会跨租户** |
| 租户来源 | `TokenSession` 增 `tenantId`，登录时用原生 SQL 跨租户查用户 | 登录发生在租户确定之前，必须绕过 `@TenantId` |
| 服务间传播 | 内部请求头 `X-Tenant-Id`（`TenantHeaders.HEADER`） | 与既有 `X-Internal-Token` 风格一致；Feign / WebClient 出站统一注入 |
| 越权返回 | `TenantGuard` 对入口 ID 显式校验，命中 1009（HTTP 403） | `@TenantId` 是**静默过滤**，直接传他人 ID 只会得到空列表/404；门禁①要求 403，故在入口补显式校验并计数 |
| 审计聚合 | `JdbcTemplate` 原生 SQL，四段 `UNION ALL` | `@TenantId` 会把平台管理员的跨租户查询也过滤掉，必须显式控制 `tenant` 条件 |
| 脱敏 | 纯静态 `SensitiveMasker` + 四个接入点（日志 / SSE / 导出 / 审计） | 单份正则，避免多处规则漂移；无 Spring 依赖，任何模块都能调用 |
| 配额 | 总量类查 `rag_tenant` 列 + `COUNT/SUM`；频次类用 Redis 日计数；无配置时回退 `rag.tenant.quota.*` | 总量必须精确（DB 是事实源），频次要高吞吐（Redis `INCR` + 26h TTL） |
| 灰度 | `rag.tenant.enabled` + `rag.tenant.grayscale-tenants` + `rag_tenant.grayscale_enabled` | 三层：全局总闸、按租户白名单、租户表标记 |
| 软回滚 | `TenantIdentifierResolver` 在关闭时统一返回 `tenant-default` | 不删列、不迁移数据，等价 P30 前的单租户行为 |

### 2.1 与口令的差异（必须记录）

口令要求 `TenantDataGuard.java` 作为「MyBatis 拦截器自动追加 tenant_id」。本项目**没有 MyBatis**，因此：

- 自动追加能力由 Hibernate `@TenantId` 承担（`TenantIdentifierResolver` + `TenantHibernateConfiguration`）；
- `TenantGuard.java` 保留并承担「显式入口越权校验 + 跨租户计数」，两者互补：前者保证**查不到**，后者保证**直接传 ID 时返回 403**。

## 3. 备选方案与否决理由

### 3.1 引入 MyBatis 拦截器（口令原方案，否决）

现有 100+ 个 JPA Repository 方法、25 张表全部由 Hibernate 管理；为一条拦截器引入第二套 ORM 会带来双写连接、事务边界、Flyway/实体扫描的连锁改造，风险远大于收益。

### 3.2 每个 Repository 方法手写 `tenant_id` 条件（否决）

25 张表、上百个方法，任何一处漏写就是一个跨租户漏洞，且不可静态验证。`@TenantId` 把约束下沉到 SQL 生成器，才是「漏写也不越权」。

### 3.3 引入 Spring Security 多租户上下文（否决）

项目鉴权是自研 Filter + Redis token，没有 Security 过滤器链；引入后要重写认证、CSRF、匿名路径，违背「最小改动 + 可回退」。

### 3.4 物理分库 / 分 schema（暂缓）

25 张表跨 3 个服务、共用一套 MySQL；分库需要分布式事务与连接路由重构，超出 P30 范围。`tenant_id` 逻辑隔离已满足门禁，物理隔离留作后续演进。

### 3.5 只做应用层 `check`、不加 `@TenantId`（否决）

无法满足门禁①的「漏写 SQL 也不会跨租户查数据」。

## 4. 组件与数据流

### 4.1 上下文链路

```text
POST /api/auth/login (userId, password)
  → AuthService.login → UserRepository.findAnyTenantById（原生 SQL，绕过 @TenantId）
  → TokenSession(userId, ..., pwdEpoch, tenantId) 写入 Redis

业务请求 (X-Auth-Token)
  → UserContextFilter（HIGHEST_PRECEDENCE）
      → AuthService.resolveSession → TenantContext.set(tenantId, enabled, desensitize) + MDC.put(tenant_id)
      → finally TenantContext.clear() + MDC.remove(tenant_id)
  → 业务层（@TenantId 自动过滤）/ TenantGuard 显式校验
  → 出站 Feign：X-Tenant-Id；出站 WebClient(SSE)：X-Tenant-Id
  → 下游 TenantHeaderFilter（仅 /internal/**）还原 TenantContext + MDC
```

`TokenSession` 为 7 参 record，末尾新增 `String tenantId`；老 token 反序列化后该字段为 `null`，回退 `tenant-default`。

### 4.2 Hibernate 多租户

- `backend/common-core/src/main/java/com/rag/common/tenant/TenantIdentifierResolver.java`：
  `resolveCurrentTenantIdentifier()` 返回 `TenantContext.isEnabled() ? TenantContext.currentTenant() : TenantContext.DEFAULT_TENANT`；
- `TenantHibernateConfiguration` 通过 `HibernatePropertiesCustomizer` 注册 `AvailableSettings.MULTI_TENANT_IDENTIFIER_RESOLVER`；
- 25 个实体统一加：
  `@TenantId @Column(name = "tenant_id", nullable = false, length = 64) private String tenantId;`
- 唯一例外是租户主表 `RagTenantEntity`（平台需要跨租户读取）。

### 4.3 显式越权校验（TenantGuard）

`TenantGuard` 是 `@Component`，同时暴露 `static get()` 供非 Spring 上下文调用；方法：

| 方法 | 校验对象 | 失败行为 |
|---|---|---|
| `checkTenantId(tenantId)` | 请求租户 vs 当前租户 | 1009 + 计数 |
| `checkKb(kbId)` | `kb_space.tenant_id` | 1009 + 计数 |
| `checkSession(sessionId)` | `sessions.tenant_id` | 1009 + 计数 |
| `checkDoc(docId)` | `documents.tenant_id` | 1009 + 计数 |

计数指标：`rag.tenant.cross_tenant_block{source,target}`。

接线点：`KbRbacService.require`（知识库入口）、`SessionService.mustGetOwned`（会话入口）、`DocController`（文档入口）。

### 4.4 脱敏

`SensitiveMasker`（`backend/common-core/src/main/java/com/rag/common/tenant/SensitiveMasker.java`）内置四类规则 + 自定义正则：

| 类型 | 正则要点 | 掩码样例 |
|---|---|---|
| 手机号 | `1[3-9]\d{9}`，前后非数字 | `138****5678` |
| 身份证 | 18 位，保留前 6 后 4 | `110101********1234` |
| 邮箱 | 本地部分保留首字符 | `a***@example.com` |
| 银行卡 | 16–19 位，保留前 4 后 4 | `6222********0123` |
| 自定义 | `rag.tenant.desensitize.custom-patterns`，命中整体替换 `***` | `EMP-1234` → `***` |

四个接入点：

1. **日志**：`MaskingMessageConverter extends ch.qos.logback.classic.pattern.MessageConverter`，`logback-spring.xml` 用 `%maskedMsg` 输出，pattern 含 `[tenant=%X{tenant_id:-}]`；
2. **SSE**：`MaskingSseSink implements SseStreamSink`，包装 `SseEmitterSink`，对 `SseStreamPacket` 执行 `mapTexts(SensitiveMasker::maskIfEnabled)`（不可变报文，返回副本）；
3. **数据集导出**：`DatasetExporter` 的 JSONL/CSV 携带 `tenant_id`，user/assistant/chunk 文本与 query 均走 `maskIfEnabled`；
4. **审计导出与工单**：`GlobalAuditController` 逐字段 `maskObject`；`AlarmTicketService.view()` 对 operator/handleNote/metric/samples 脱敏。

开关：全局 `rag.tenant.desensitize.enabled`，按租户关闭 `rag.tenant.desensitize.disabled-tenants`；请求级开关写入 `TenantContext.desensitizeEnabled`。

### 4.5 配额

`TenantQuotaService`：

| 配额 | 计量方式 | 触发点 |
|---|---|---|
| 文档总量 `doc_limit` | `COUNT(*) FROM documents WHERE tenant_id=? AND deleted_at IS NULL` | `DocController.upload` |
| 分片总量 `chunk_limit` | `SUM(chunk_count)` + 增量 `kept.size()` | `ImportTaskProcessor`（EMBEDDING 前） |
| 会话总量 `session_limit` | `COUNT(*) FROM sessions` | `SessionController.create` |
| 每日导出 `export_daily_limit` | Redis `tenant:quota:export:{tenant}:{date}` | 挖掘导出、审计导出 |
| 每日模型调用 `model_daily_limit` | Redis `tenant:quota:model:{tenant}:{date}` | `ChatService.begin` |

超限抛 `BizException(TENANT_QUOTA_EXCEEDED=1010)`，挖掘导出返回 HTTP 429；达到 `alert-ratio`（默认 0.8）或超限时调用 `AlarmTicketService.createOrMerge` 生成/合并 P25 工单，Redis 键 `tenant:quota:warn:{tenant}:{type}:{date}` 去重。

### 4.6 全局审计与大盘

`TenantAdminService.audit` 的原生 SQL 结构：

```sql
SELECT * FROM (
  TOOL_CALL   -- agent_tool_audit(trace_id, tool_name, user_id, success, ...)
  UNION ALL MODEL_ROUTE  -- rag_model_route_event(event_type, engine_mode, model_id, ...)
  UNION ALL MINING       -- rag_retrieval_sample(feedback_operator AS actor, mining_label, ...)
  UNION ALL REINDEX      -- rag_reindex_task(operator AS actor, status, ...)
) audit_view WHERE 1=1 [AND tenant_id=?] [AND event_time>=?] [AND event_time<=?]
ORDER BY event_time DESC LIMIT ?
```

> 注意：`rag_retrieval_sample` 的提交人列是 `feedback_operator`（不是 `operator`），`rag_reindex_task` 才是 `operator`；写错会报 `Unknown column 'operator' in 'field list'`。

角色：`users.tenant_role` ∈ {`PLATFORM_ADMIN`,`TENANT_ADMIN`,`MEMBER`}；平台管理员可看全租户或指定租户，租户管理员只能看本租户（指定他人 1009），普通成员 1009。

### 4.7 指标

| 指标 | 类型 | 标签 |
|---|---|---|
| `rag.tenant.quota.usage` | Gauge | `tenant_id`、`quota_type` |
| `rag.tenant.cross_tenant_block` | Counter | `source`、`target` |
| `rag.tenant.isolation.enabled` | Gauge | `tenant_id` |
| `rag.agent.run` / `run.duration` / `tool.calls` / `tool.duration` / `approval` / `snapshot` / `engine.switch` | 沿用 P27 | 追加 `tenant` |
| `rag.model.route` / `rag.model.call` / `rag.model.call.duration` | 沿用 P28 | 追加 `tenant` |
| `rag.mining.mined` / 挖掘 timer | 沿用 P29 | 追加 `tenant` |

> 模型健康/熔断状态 Gauge 保持全局，不加租户标签，避免同一 `(engine, model)` 被重复注册。

## 5. 决策顺序与不变量

1. 先建租户上下文（Filter/TenantHeaderFilter），再触达任何业务表；
2. 所有业务表读取由 `@TenantId` 兜底，入口 ID 再走 `TenantGuard`；
3. 平台级查询（租户列表、全局审计、大盘）走 `JdbcTemplate` 并显式写 `tenant_id` 条件；
4. 导出、SSE、日志、工单四个出口统一走 `SensitiveMasker`，不允许各写一份正则；
5. 频次配额只增不减（Redis 日键 26h TTL），总量配额实时查 DB；
6. `rag.tenant.enabled=false` 时解析器统一返回 `tenant-default`，`TenantGuard` 直接放行，等价 P30 前行为。

## 6. 后果

### 6.1 正面

- 25 张表具备租户维度，跨租户查询在 SQL 层被自动阻断；
- 直接传他人 kbId/sessionId/docId 返回 403（1009）并计数，可告警；
- 敏感字段在日志/SSE/导出/审计四个出口统一掩码，可按租户关闭；
- 配额超限前置拦截并联动 P25 工单，避免单租户打爆共享资源；
- 平台管理员有全局审计视图，租户管理员只能看本租户。

### 6.2 负面 / 边界

- `@TenantId` 依赖 Hibernate 的 SQL 生成，原生 SQL（JdbcTemplate）不会自动加条件，必须人工保证；
- 开启隔离后，历史 token 没有 `tenantId`，会被当成 `tenant-default`，需要用新 token 才能切到其他租户；
- 跨租户的合法场景（平台运营）必须走 `JdbcTemplate`，不能复用 JPA Repository；
- 逻辑隔离仍共用一套库表，超大规模租户需评估物理隔离（见 3.4）。

## 7. 回滚

1. 软回滚（优先）：Nacos 发布 `rag.tenant.enabled=false` → 解析器统一返回 `tenant-default`，`TenantGuard` 放行，退回空间维度权限；
2. 局部关闭脱敏：`rag.tenant.desensitize.enabled=false`；
3. 代码回滚：`git revert <P30 commit>` → 基线 `41c7f08`，P29 难例闭环保留；
4. 数据：`tenant_id` 列与 `rag_tenant` 表保留不删，重新开启隔离可继续使用。

## 8. 验证记录（2026-11-26）

见 `docs/multi-tenant-isolation.md` 第 13 节「门禁证据（本机实测）」：门禁①–⑦全部通过，单测 1138、双引擎 E2E 各 10/10、`e2e-demo` 10/10。
