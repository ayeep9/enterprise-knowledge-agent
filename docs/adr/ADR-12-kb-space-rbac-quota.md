# ADR-12 知识库空间 RBAC 与配额规范（P19）

> 状态：已落地（feature/distributed-agent）
> 基线：P18 `1cde06e` → 本 ADR 对应 P19 提交
> 范围：`backend/rag-kb`（`com.rag.kb.space.*`、`com.rag.kb.config.*`、`com.rag.kb.entity/repository` 增量）+ `backend/gateway-service`（`com.rag.gateway.kb.KbSpaceMemberController`、Flyway V10）+ `backend/common-core`（`ErrorCode`、`DocumentRepository`）
> 关联：P17 导入流水线（ADR-10）、P18 回收站与快照（ADR-11）、P12 审计表 `agent_tool_audit`

---

## 1. 背景与目标

P17 引入 `kb_space` 后，权限判断只有两种：`KbSpaceGuard` 的「owner 或平台 ADMIN」。随空间数量增长出现三个问题：

1. **无法协作**：除 owner 外任何人写入都要先改 owner 字段，没有「编辑/只读」中间态；
2. **无法管控资源**：单空间可以无限导入文档/切片/存储，MinIO 与 Milvus 容量无上限；
3. **无法按空间运维**：停用/删除一个空间只能改库，且没有空间维度的审计留痕。

P19 目标（口令 m08236）：

| # | 目标 | 落地结论 |
|---|---|---|
| 1 | 空间生命周期（创建/编辑/停用/启用/软删） | `KbSpaceService`，status=ACTIVE/DISABLED/DELETED |
| 2 | 四角色 RBAC（OWNER/ADMIN/EDITOR/READER） | `KbRole` + `KbRbacService` + `@RequireKbRole` 切面 |
| 3 | 空间级配额（文档数/切片数/存储字节） | `KbQuotaService` + `KbSpaceMetricCollector` |
| 4 | 全链路权限收敛（导入/删除/快照/恢复/重推） | 旧切面内委派 RBAC + 全部写入方法加注解 |
| 5 | 空间维度审计 | `SpaceAuditPublisher`（`tool_name=kb-space`） |
| 6 | 配额指标可观测 | `GET /api/kb/spaces/{kbId}/quota`、`/usage` |
| 7 | Nacos 灰度（指定 spaceId 禁用） | `ai.kb.space.disabled-spaces` 热生效 |

**不动的东西**：RAG 检索链路（P8）、摄入去重与 BM25 持久化（P9）、导入流水线业务（P17）、回收站/快照业务（P18）——P19 只在权限切面与写入入口加一层判定。

---

## 2. 数据模型与迁移（Flyway V10）

脚本：`backend/gateway-service/src/main/resources/db/migration/V10__kb_space_member_rbac.sql`

```sql
ALTER TABLE kb_space ADD COLUMN status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
                     ADD COLUMN description VARCHAR(512),
                     ADD COLUMN updated_at DATETIME(3),
                     ADD COLUMN deleted_at DATETIME(3),
                     ADD COLUMN deleted_by VARCHAR(64),
                     ADD INDEX idx_kb_space_status (status);

CREATE TABLE kb_space_member (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  kb_id VARCHAR(64) NOT NULL,
  user_id VARCHAR(64) NOT NULL,
  role VARCHAR(16) NOT NULL,
  granted_by VARCHAR(64),
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3),
  UNIQUE KEY uk_kb_member (kb_id, user_id),
  KEY idx_kb_member_user (user_id)
);

CREATE TABLE kb_space_quota (
  kb_id VARCHAR(64) PRIMARY KEY,
  max_documents INT NOT NULL DEFAULT 0,
  max_chunks INT NOT NULL DEFAULT 0,
  max_storage_bytes BIGINT NOT NULL DEFAULT 0,
  updated_by VARCHAR(64),
  updated_at DATETIME(3)
);

INSERT INTO kb_space_member (kb_id, user_id, role, granted_by)
SELECT s.kb_id, s.owner_id, 'OWNER', 'system'
FROM kb_space s
WHERE NOT EXISTS (SELECT 1 FROM kb_space_member m WHERE m.kb_id = s.kb_id AND m.user_id = s.owner_id);
```

- **存量兼容**：迁移脚本直接把 `kb_space.owner_id` 写成 OWNER 成员行；应用启动时 `KbSpaceConfiguration#kbSpaceOwnerMigrationRunner` 再跑一次幂等补行（`[KbSpace] 存量 owner 成员迁移完成 count=N`），两者互为兜底。
- **0 表示不限**：配额三列默认 0（不限），实际取值优先读 `kb_space_quota` 行，缺行回落 `ai.kb.space.default-max-*`。
- `init/mysql/init.sql` 同步建两张表（与 P18 的 `kb_doc_snapshot` 同策略：init.sql 只保证空库可起，存量库由 Flyway 补齐）。
- **不改** `kb_import_task`、`kb_doc_snapshot`（口令硬约束）。

---

## 3. 角色模型与权限矩阵

`com.rag.kb.space.rbac.KbRole`：OWNER(4) > ADMIN(3) > EDITOR(2) > READER(1)，`atLeast(required)` 做层级比较。

| 操作 | 注解要求 | 说明 |
|---|---|---|
| 查看空间 / 成员列表 / 快照列表 / 配额查询 | READER，write=false | 只读 |
| 导入上传、死信重推、覆盖上传、版本回滚 | EDITOR，write=true | 写文档 |
| 软删除、恢复、硬删、索引清理重试 | ADMIN，write=true | 回收站管理 |
| 编辑空间、停用、启用、配额修改、成员增删改 | ADMIN，write=true | 空间管理 |
| 删除空间 | **OWNER**，write=true | 只有所有者能删空间 |
| 授予 ADMIN 角色 / 变更或移除 OWNER | OWNER | `仅空间所有者可授予 ADMIN 角色` / `空间所有者角色不可变更` / `所有者不可移除` |

平台管理员（`users.role=ADMIN`）在 `ai.kb.space.allow-platform-admin=true`（默认）时旁路，视作 ADMIN 角色（实测 alice 读 bob 的空间返回 `role=ADMIN`）。

---

## 4. 鉴权链路

```
HTTP → Controller（UserContext.currentUserId）
     → @RequireKbRole 方法注解
     → 切面（二选一）
        · KbRbacAspect（新端点：space/**、controller 直调）
        · KbImportPermissionAspect / KbDocPermissionAspect（P17/P18 旧端点，内部委派）
     → KbRbacService.require(kbId, userId, required, write, action, traceId)
        ├ 空间不存在 → 个人空间自动创建；非个人空间 → SPACE_DENIED
        ├ status=DELETED → 拒绝
        ├ status=DISABLED 或 Nacos disabled-spaces → 写操作拒绝；读按 read-allowed-when-disabled
        ├ roleOf：成员表 → owner 行懒迁移 → 平台 ADMIN 旁路
        └ 角色不足 → 审计 SPACE_DENIED + KbAccessDeniedException(403/1003)
```

**收敛策略（关键设计决策）**：口令要求「旧单 owner 判断全部下线」，但 P17/P18 的 610 条基线测试直接构造 `KbImportPermissionAspect(guard, repo)` / `KbDocPermissionAspect(repo, guard, publisher)`。因此：

- 保留旧构造器（单测用）+ 新增带 `KbRbacService`/`KbSpaceProperties` 的重载构造器（Spring 用 `@Autowired` 那个）；
- `rbacEnabled=true` → 旧切面改走 `rbac.require(...)`，角色取方法上的 `@RequireKbRole`（缺省 EDITOR/ADMIN）；
- `rbacEnabled=false` → 回退原 `KbSpaceGuard` owner/ADMIN 逻辑（回滚路径）；
- `KbRbacAspect` 遇到方法同时带 `@RequireKbOwner`/`@RequireKbDocOwner` 时**直接放行**，由旧切面内部委派，避免双校验双审计。

---

## 5. 空间生命周期

| 动作 | 端点 | 规则 |
|---|---|---|
| 创建 | `POST /api/kb/spaces` | 名称必填；`kbId=kb-{user}-{6hex}`；同时写 OWNER 成员行；审计 SPACE_CREATED |
| 编辑 | `PUT /api/kb/spaces/{kbId}` | ADMIN；只更新非空字段；审计 SPACE_UPDATED |
| 停用 | `POST /api/kb/spaces/{kbId}/disable` | ADMIN；status=DISABLED；写操作 403「空间已停用，禁止写操作」，读按 `read-allowed-when-disabled`；审计 SPACE_DISABLED |
| 启用 | `POST /api/kb/spaces/{kbId}/enable` | ADMIN（write=false，允许停用态自救）；status=ACTIVE；审计 SPACE_ENABLED |
| 软删除 | `DELETE /api/kb/spaces/{kbId}` | **OWNER**；空间内存在未删除文档 → `code=2015 SPACE_DELETE_BLOCKED`；否则 status=DELETED + deleted_at/by；**已回收站文档保留**（等 P18 TTL 清理）；审计 SPACE_DELETED |

---

## 6. 配额与指标采集

`KbSpaceMetricCollector.collect(kbId)`：

| 指标 | 来源 | 备注 |
|---|---|---|
| documents | `documents COUNT WHERE kb_id=? AND deleted_at IS NULL` | 回收站文档不占文档配额 |
| chunks | `COALESCE(SUM(chunk_count),0)` 同上过滤 | 与 Milvus 实际行数一致（实测 5 片 = 5 行） |
| storageBytes | MinIO `listObjects(bucket, prefix="kb/{kbId}/", recursive)` 累加 | 异常回落 `kb_import_task.file_size` 求和，`storageSource=minio/task-fallback/none` |

`KbQuotaService.checkCanAdd(kbId, addDocs, addChunks, addBytes, user, traceId)`：

- `ai.kb.space.quota-enabled=false` → 直接放行；
- 三项任一 `当前 + 增量 > 限额`（限额 0 = 不限）→ 审计 `QUOTA_EXCEEDED`；
- `allow-queue-when-exceeded=true` 只告警放行（仅审计，不抛），默认 false 抛 `BizException(SPACE_QUOTA_EXCEEDED=2011)`，message 形如 `空间文档数配额已满（上限 2，当前 2，本次 +1）`；
- 调用点：`KbImportPipelineService.uploadBatch`（按 文件数/0/累计 fileSize）与 `KbDocRecycleService.restore`（1/0/0）。**TTL 清理与索引清理不计入配额**（口令硬约束 3）。

---

## 7. 灰度开关（12 键，全部 Nacos 热刷新）

| 键 | 默认 | 说明 |
|---|---|---|
| `ai.kb.space.enabled` | true | 总开关；false → 所有空间端点 503（code=9999） |
| `ai.kb.space.rbac-enabled` | true | false → 回退旧单 owner 逻辑 |
| `ai.kb.space.quota-enabled` | true | false → 不校验配额 |
| `ai.kb.space.audit-enabled` | true | false → 不写空间审计 |
| `ai.kb.space.default-max-documents` | 1000 | 空间默认文档上限 |
| `ai.kb.space.default-max-chunks` | 100000 | 默认切片上限 |
| `ai.kb.space.default-max-storage-bytes` | 1073741824 | 默认存储上限（1 GiB） |
| `ai.kb.space.allow-queue-when-exceeded` | false | true → 超限只审计放行 |
| `ai.kb.space.read-allowed-when-disabled` | true | 停用空间是否仍可读 |
| `ai.kb.space.allow-platform-admin` | true | 平台 ADMIN 旁路 |
| `ai.kb.space.disabled-spaces` | [] | 灰度禁用的 spaceId 列表（大小写不敏感） |
| `ai.kb.space.max-page-size` | 100 | 成员/空间分页上限，clamp 1–500 |

`KbSpaceEnvironmentPostProcessor`（order=MIN+32）只把前 10 个键写入属性源（`AI_KB_SPACE_*` 环境变量 addFirst 覆盖；默认值 addLast），`disabled-spaces` 与 `max-page-size` 完全交给 Nacos/yml。

---

## 8. 空间审计

`SpaceAuditPublisher.publish(event, user, traceId, kbId, role, target, detail)` 复用 P12 审计表：

- `tool_name = kb-space`（与 `kb-import`、`kb-recycle`、`agent-stream` 并列）；
- 成功事件 `success=true`，失败事件（`QUOTA_EXCEEDED`/`SPACE_DENIED`）`success=false` 且 `error_type` 即事件名；
- `input_summary` 固定三段：`spaceId=..., role=..., target=...`；`output_summary` 为可读细节；
- 事件集：SPACE_CREATED / SPACE_UPDATED / SPACE_DISABLED / SPACE_ENABLED / SPACE_DELETED / MEMBER_ADDED / MEMBER_REMOVED / ROLE_CHANGED / QUOTA_UPDATED / QUOTA_EXCEEDED / SPACE_DENIED / OWNER_MIGRATED；
- 查询：`GET /internal/tool-audit/list?toolName=kb-space&success=false`（普通用户 scope=SELF，ADMIN scope=ALL）。

---

## 9. 门禁实测证据（2026-11-22，gateway 单进程 18180 pid 23340 + 真实 Ollama）

| 门禁 | 结果 | 关键证据 |
|---|---|---|
| ① 空间生命周期 | ✅ | 创建 `kb-alice-bd0e6a`→编辑描述→上传 doc 179 SUCCESS→有文档删除被拦 `code=2015 空间内存在 1 篇未删除文档`→停用后上传 403「空间已停用，禁止写操作」→启用→doc 179 移入回收站→删空间 `status=DELETED deletedBy=alice`；DB 中 doc 179 `deleted_at` 保留 = 文档进回收站 |
| ② RBAC 矩阵 | ✅ | READER：读 200 / 上传·删文档·改配额·管成员 全 403「角色权限不足：需要 EDITOR/ADMIN，当前 READER」；EDITOR：上传 SUCCESS(doc 181)、删文档 403 «需要 ADMIN»；ADMIN：删文档/改配额 200、删空间 403 «需要 OWNER»、自授 ADMIN 403「仅空间所有者可授予 ADMIN 角色」、改 OWNER 角色 `code=2014`；跨空间 bob→kb-alice 403「无成员身份」；V10 迁移后 `kb_space_member` 存量 owner 均为 OWNER |
| ③ 配额拦截 | ✅ | 文档上限=2 时第二个上传 `code=2011 空间文档数配额已满（上限 2，当前 2，本次 +1）`，上调 10 后同一文件 SUCCESS(doc 183)；存储上限 1024B → `空间存储配额已满（上限 1024 字节，当前 440，本次 +17029）`；切片上限 1 → `空间分片数配额已满（上限 1，当前 3，本次 +0）`；指标对齐：documents=4=DB 未删行数、chunks=5=SUM(chunk_count)=Milvus 实际行数 5、storageBytes=17469=MinIO 前缀合计=任务 fileSize 合计 |
| ④ 全链路收敛 | ✅ | 导入(EDITOR)/死信重推(EDITOR)/软删·恢复·硬删·清理重试(ADMIN)/覆盖上传·回滚(EDITOR)/快照(READER) 全部按注解判定；READER 重推死信 403、EDITOR 重推 200（task 26 DEAD→UPLOADED→SUCCESS doc 186）；覆盖上传生成快照 v1、回滚再生成 v2(reason=ROLLBACK)；`rbac-enabled=false` 时 bob 上传 403「仅空间所有者或管理员可操作该知识库」= 旧逻辑接管 |
| ⑤ 空间灰度 | ✅ | `disabled-spaces=[kb-alice-c019c7]` 下发后（免重启）bob 上传 403「空间已停用」、读空间/任务/回收站仍 200；再下发 `read-allowed-when-disabled=false` → 读空间 403「只读检索已关闭」、写仍 403；复原基线后读写恢复（bob 上传 SUCCESS doc 188） |
| ⑥ 基线回归 | ✅ | `mvn -B -o test` = FILES 119 / TESTS **681** / FAIL 0 / ERR 0（610 基线 + 71 新增）；E2E `scripts/e2e-demo.ps1` 10/10；SSE `/internal/agent/stream/chat` = meta 1 / chunk 81 / completion 1、seq 单调；工具调用 daysBetween=30 天、非法日期返回校验消息；混合检索日志 `[RetrievalPipeline] 重排完成 rerank=bge-m3 候选7片 … 耗时427ms` |
| ⑦ 空间审计 | ✅ | `/internal/tool-audit/list?toolName=kb-space` total=51，分布：SPACE_DENIED 23、ROLE_CHANGED 5、QUOTA_UPDATED 6、QUOTA_EXCEEDED 3、OWNER_MIGRATED 3、SPACE_CREATED 3、SPACE_UPDATED 2、MEMBER_ADDED 2、MEMBER_REMOVED 1、SPACE_DELETED 1、SPACE_ENABLED 1、SPACE_DISABLED 1；样例 `spaceId=kb-alice-c019c7,role=OWNER,target=bob → 角色 READER -> EDITOR`、`空间分片数配额已满（上限 1，当前 3，本次 +0）；quota doc=10 chunk=1 storage=104857600，usage doc=3 chunk=3` |

---

## 10. 踩坑与经验

1. **Nacos 删键不回落默认值**：`@ConfigurationProperties` 在 EnvironmentChangeEvent 时对同一实例重绑定，环境里**消失**的键保持旧值（本次 read-allowed-when-disabled=false 在配置复原后仍旧生效）。复原手段 = 显式下发默认值，或重启。文档与脚本必须按「显式覆盖」而非「删键」设计回滚。
2. **Nacos YAML 重复顶层键会被静默丢弃**：连续 publish 时若把新块追加到已含 `ai:` 的旧内容后，整块可能不生效。每次发布都从**基线文件**（252 字节）重新拼装单块。
3. **旧切面加注解会双校验**：`KbRbacAspect` 与 P17/P18 切面都匹配同一方法时，先判「方法是否带旧注解」直接放行，否则出现两次 DENIED 审计。
4. **`@Aspect` 不能既 `@Component` 又 `@Bean`**（P18 教训复用）：`KbRbacAspect` 只在 `KbSpaceConfiguration` 里以 `@Bean` 装配。
5. **Mockito 与基本类型**：`countByKbId` 返回 `long`，`thenReturn(1)` 编译报「找不到适用方法」，必须写 `1L`；视图 `memberCount` 是 `Long`。
6. **Mock 必须精确匹配 traceId**：`rbac.require(kbId, user, role, write, action, traceId)` 的 stub 若用任意匹配，service 里返回 null 会 NPE。
7. **覆盖上传后立刻回滚会 1001**：覆盖任务仍在进行中时回滚被「进行中任务」守卫拒绝，稍后重试成功（本 ADR 实测第二次 rollback code=0）。
8. **`docker exec mysql -e` 在 MSYS 下会被吞参数**（打出 mysql 帮助）：SQL 写文件后 `docker exec -i rag-mysql mysql ... --table < logs/q19.sql`。
9. **PowerShell 控制台 GBK**：python 脚本输出中文需 `PYTHONIOENCODING=utf-8`，否则回执与日志全是乱码。
10. **`SessionVO` 字段是 `id` 不是 `sessionId`**：新流压测/回归建会话后取 `data.id`。

---

## 11. 禁用 / 回滚场景

| 场景 | 操作 |
|---|---|
| 临时关闭空间模块 | Nacos `ai.kb.space.enabled=false` → 端点 503（需重启？否，运行期判定） |
| 回退旧单 owner 鉴权 | Nacos `ai.kb.space.rbac-enabled=false`（免重启，实测生效） |
| 关闭配额校验 | Nacos `ai.kb.space.quota-enabled=false`（既有文档与切片不删除，回滚后可继续写入） |
| 代码回滚 | `git revert <P19 commit>` → 回 `1cde06e`；V10 表保留，旧代码忽略成员表且 `status` 有默认值 ACTIVE，存量 owner 逻辑不受影响 |
| 配置复原 | `scripts/rag-retrieval-mode.ps1 -Mode reset`（rag-gateway.yaml 回 252 字节基线，sha1 `e7b743cd35e3`） |

---

## 12. 遗留风险

1. **导入任务列表未纳入 RBAC**：`ImportTaskQueryService` 仍用 `KbSpaceGuard`（owner 或平台 ADMIN，普通成员只见自己任务），所以「停用空间 + 只读关闭」时任务列表仍可读——属 P17 既有口径，P19 未改。
2. **配额是软实时**：`checkCanAdd` 在受理时读快照，并发上传可能瞬时超限（无分布式锁）；如需硬上限需在配额判定处加 Redis 锁。
3. **存储指标依赖 MinIO 列举**：空间文档量大时 `listObjects` 有延迟；已提供 task-fallback，但两者在对象被手工删除时会短暂不一致。
4. **平台管理员旁路可关闭**（`allow-platform-admin=false`）后，运维需先把自己加成成员，否则无法进任意空间。
5. **成员变更即时生效**：被移除者进行中的导入任务不会被中断（任务按提交时身份跑完）。
6. **V10 建表在 gateway-service 迁移目录**：与 P17/P18 一致（单进程部署），拆分为独立 rag-kb 服务后需调整规划。

---

## 13. 交付物清单

| # | 交付物 | 落点 |
|---|---|---|
| 1 | Flyway V10 | `backend/gateway-service/src/main/resources/db/migration/V10__kb_space_member_rbac.sql` |
| 2 | 空间&成员 Controller | `backend/gateway-service/src/main/java/com/rag/gateway/kb/KbSpaceMemberController.java` |
| 3 | 角色枚举 + 判定服务 | `backend/rag-kb/.../space/rbac/{KbRole,KbRbacService}.java` |
| 4 | 空间主服务 + 配额服务 | `backend/rag-kb/.../space/{KbSpaceService,KbQuotaService}.java` |
| 5 | 指标采集 | `backend/rag-kb/.../space/metric/{KbSpaceUsage,KbSpaceMetricCollector}.java` |
| 6 | 注解 + 切面 | `backend/rag-kb/.../space/aspect/{RequireKbRole,KbRbacAspect}.java` |
| 7 | 审计 | `backend/rag-kb/.../space/audit/{SpaceAuditEvent,SpaceAuditPublisher}.java` |
| 8 | 配置类 + EPP | `backend/rag-kb/.../config/{KbSpaceProperties,KbSpaceEnvironmentPostProcessor,KbSpaceConfiguration}.java` |
| 9 | 单测（8 类 71 例） | `backend/rag-kb/src/test/java/com/rag/kb/space/**`、`backend/gateway-service/src/test/java/com/rag/gateway/kb/KbSpaceMemberControllerTest.java` |
| 10 | ADR-12 | 本文件 |
| 11 | 文档 | `SESSION_STATE.md`、`docs/nacos-container-guide.md` §23 |
