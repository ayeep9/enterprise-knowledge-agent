# ADR-13：知识库混合检索多级缓存（L1 Caffeine + L2 Redis）+ 精准失效 + 预热 + 命中率观测

- 状态：已落地（P20）
- 日期：2026-11-22
- 分支：feature/distributed-agent（基线 4dfba8d → 本次提交）
- 关联：P8 混合检索/重排、P9 BM25 持久化、P17 异步导入、P18 回收站/快照、P19 空间 RBAC、P12 审计与分布式限流

## 1. 背景与问题

P8 之后检索链路本身已优化（向量 + BM25 + RRF 融合 + bge-m3 重排），但**重复问句仍全额付费**：
同一空间、同一问句、同一参数每次都要走 Milvus 向量召回、BM25 内存检索、RRF 融合、重排模型推理，
实测单次检索 300ms~9s（重排占大头）。知识库场景问句高度重复（「请假流程」「报销标准」），
属于典型可缓存热点。

P20 目标：在**不改检索业务代码**的前提下，于混合检索入口加多级缓存（L1 本地 + L2 Redis），
并提供文档/空间粒度的精准失效、后台预热、命中率指标与灰度开关。

## 2. 核心设计：装饰器 + AOP，检索链路零改动

检索真实入口：`backend/rag-service/src/main/java/com/rag/rag/retrieve/HybridRetriever.java:151`
`public List<HybridChunk> retrieve(String query, Set<Long> visibleDocIds)`。

```
RagSubAgent.retrieve → RetrievePort(Local/Remote) → HybridRetriever#retrieve
                                                        ↑
                             RetrievalCacheAspect(@Around) ← RetrievalCacheDecorator
                                L1 Caffeine → L2 Redis → loader()=原方法
```

- 切面：`backend/rag-kb/src/main/java/com/rag/kb/retrieval/cache/RetrievalCacheAspect.java`
  `@Around("execution(* com.rag.rag.retrieve.HybridRetriever.retrieve(..)) && args(query, visibleDocIds)")`
  → `decorator.retrieve(query, visibleDocIds, () -> proceed(pjp))`；回源异常经 `LoaderFailure` 解包后原样抛出。
- 装饰器：`.../cache/RetrievalCacheDecorator.java`，构造 8 参（properties、keyGenerator、L1、L2、hydrator、metrics、documentRepository、retrievalSettings）。
- 选择 AOP 而非「实现 RetrievePort 装饰器」的原因：rag-kb 不依赖 agent-service（RetrievePort 在 agent-service），
  反向依赖会成环；AOP 让 rag-service / agent-service 代码零改动，也满足硬约束 1。

**生效范围（需知晓）**：缓存只在 classpath 含 rag-kb 的进程生效 —— 当前 gateway 单进程（含 rag-kb）
下有效；`rag.call-mode=remote` 时 rag-service 独立进程不加载 rag-kb，remote 模式暂无缓存（见 §9）。

## 3. 缓存 key 契约

`RetrievalCacheKeyGenerator`（`.../cache/RetrievalCacheKeyGenerator.java`）：

```
{prefix}v1:{scope}:{paramSig}:{queryHash}:{visibleHash}
kb:retrieval:v1:multi-72ea2c6e:f76bc54f8303:8f768df0b5e7e950:a25b01934fac
```

| 段 | 算法 | 作用 |
|---|---|---|
| scope | 可见集反查 documents.kb_id：单空间=kbId；多空间=`multi-<sha8>`；空=`none` | 跨空间隔离 |
| paramSig | `RetrievalParams` 15 字段（hybrid/vectorTopK/bm25TopK/fusion/rrfK/alpha/beta/rerank...）sha256-12 | 参数变更即换 key |
| queryHash | 去首尾空白 + 空白折叠 + 小写后 sha256-16 | 同义问句归一 |
| visibleHash | 排序后的可见 docId 集合 sha256-12 | **权限快照隔离** |

**与口令的偏差（重要）**：口令要求「READER/EDITOR/ADMIN 查询同一空间共用同一 key，缓存不做权限分片」。
本项目权限过滤发生在**检索过程中**（Milvus filter 下推 + BM25 visible 过滤），不是检索后过滤；
若不同权限共用 key，低权限用户会命中高权限结果 → 越权。因此 key 绑定 `visibleHash`：
同用户同权限快照命中，权限变化自动换 key。实测 bob 与 alice 同问句 key 不同（scope/visibleHash 均不同）。

## 4. 两级缓存

| 层 | 实现 | 存储内容 | 默认 TTL | 说明 |
|---|---|---|---|---|
| L1 | `impl/CaffeineLocalCache.java` | 编码串（`RetrievalCacheCodec`） | 30s | 单实例高速兜底；TTL 热变更自动重建 |
| L2 | `impl/RedisDistributedCache.java` | 同编码串 + 倒排集合 | 300s | 多实例共享；异常降级不抛 |

存储抽象 `store/CacheStringStore.java`（get/set/delete/addToSet/setMembers/countKeys/scanKeys/deleteByPrefix）：
- `store/RedisStringStore.java`：`StringRedisTemplate`，SCAN COUNT=500、上限 20000 key，deleteByPrefix 每批 200。
- `store/InMemoryCacheStringStore.java`：无 Redis 兜底 + 单测 Stub。

**缓存不存正文（硬约束 4）**：`RetrievalCacheEntry` 只有
`(docId, chunkIndex, title, vectorScore, bm25Score, rrfScore, source, rank)`；
命中后用 `ChunkContentHydrator` 按 `(docId,chunkIndex)` 重新水合正文：
先查 `Bm25Index.chunkOf(docId,chunkIndex)`（内存），缺失的再 `MilvusVectorStore.queryChunksByDocIds(docIds)` 批量反查。
任一片水合失败 → 返回 `Map.of()` → 按未命中回源真实检索（日志 `水合不完整 期望N片 实得M片`）。

## 5. 失效策略（文档级 / 空间级 / MQ 异步）

事件：`event/RetrievalCacheInvalidEvent.java`（record：scope、docId、reason、source、timestamp）。
MQ 拓扑：`RetrievalCacheMqConstants`（exchange `rag.kb.cache.invalid.exchange`、queue `rag.kb.cache.invalid.queue`、rk `cache.invalid`），
复用 `kbConnectionFactory`；`mq-enabled=false` 时同步本地失效（`CacheInvalidationPublisher.apply`）。

| 触发 | reason | 埋点位置 |
|---|---|---|
| P17 导入成功 | `IMPORT_SUCCESS` | `pipeline/ImportTaskProcessor.java`（SUCCESS 分支） |
| P18 覆盖上传 | `DOC_OVERWRITE` | `recycle/KbDocRecycleService.java`（overwrite） |
| P18 快照回滚 | `DOC_ROLLBACK` | 同上（rollback） |
| P18 移入回收站 | `DOC_RECYCLED` | 同上（softDelete） |
| P18 恢复 | `DOC_RESTORED` | 同上（restore） |
| P18 硬删 / TTL 清理 | `DOC_PURGED` | 同上（purgeInternal） |
| P19 空间停用 | `SPACE_DISABLED` | `space/KbSpaceService.java`（disable） |
| P19 空间删除 | `SPACE_DELETED` | 同上（delete） |
| 手动 | `MANUAL-*` | `KbRetrievalCacheController` |

**倒排设计（踩坑后修正）**：初期 doc 倒排按 `(scope,docId)` 分片，而 key 的 scope 是检索时算出的
`multi-xxxx`（多空间可见集），失效事件带的是文档所属空间 `kb-alice` → 两边 scope 永远不一致，
`L1=0 L2=0` 失效失效。修正为**全局按 docId 建倒排**：
- L1：`docIndex: Map<docId, Set<cacheKey>>`（`CaffeineLocalCache.docKey(docId)`）。
- L2：`{prefix}docidx:{docId}` 集合（`RedisDistributedCache.IDX_DOC`）。
- 空间级失效兜底：`RetrievalCacheDecorator.evictScope` 先按 scope 前缀清，再对
  `documentRepository.findDocIdsByKbIdAndDeletedAtIsNull(kbId)` 逐 docId 补清（日志
  `空间级失效 scope=.. L1=.. L2=.. 文档级补充 L1=.. L2=..（空间文档 N 篇）`）。

## 6. 预热（不新增业务表）

`preheat/RetrievalPreheatService.java`：`POST /api/kb/retrieval-cache/preheat?kbId=..` body 为 query 数组。
- 可见集 = `findDocIdsByKbIdAndDeletedAtIsNull(kbId)`（该空间全部未删文档）。
- 逐 query 调用 `HybridRetriever#retrieve`（经切面自然写缓存）。
- 状态存 Redis 字符串：`{prefix}preheat:task:{taskId}` = `state|total|done|ok|fail|startedAt|finishedAt|visibleDocs|kbId|reason`，TTL 1 小时。
- 超时按 `preheat-timeout-seconds` 置 FAILED；线程优先复用 `approvalExecutor`（不新增线程池），
  不可用时退化为 2 线程 daemon 池 `cache-preheat`。
- 指标：每 query 成功 → `kb.retrieval.cache.preheat{result=success}`，失败/无命中 → `{result=failure}`。

**局限**：预热 key 用「整个空间可见集」，因此只有可见集恰好等于该空间全部未删文档的用户会命中
（单空间用户）。多空间用户的可见集不同 → key 不同（实测 bob 的 visibleHash 与空间全集不同）。
预热的重复投递可验证命中（实测第二次同空间同 query → `L1 命中 耗时1ms`）。

## 7. 指标与管理接口

指标 `metric/RetrievalCacheMetrics.java`（Micrometer，前缀 `kb.retrieval.cache.`）：
`hits{layer=l1|l2}`、`misses`、`skipped`、`invalidations`、`writes`、`preheat{result=success|failure}`；
无 MeterRegistry 时降级为 AtomicLong（status 仍可见）。

`backend/gateway-service/src/main/java/com/rag/gateway/kb/KbRetrievalCacheController.java`
（`/api/kb/retrieval-cache`）：

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| GET | `/status` | 登录用户 | stats + metrics + preheatEnabled/mqEnabled/auditEnabled（开关关也 200） |
| POST | `/invalidate?kbId=&reason=` | `@RequireKbRole(ADMIN, write=true)` | 清空该空间检索缓存 |
| POST | `/invalidate-all` | 平台管理员 | 清空全局缓存 |
| POST | `/preheat?kbId=` | `@RequireKbRole(ADMIN, write=true)` | 提交预热（body=query 数组） |
| GET | `/preheat/{taskId}` | 登录用户 | 预热进度（不存在 404 code 9998） |

开关关闭时以上写接口统一 503 code 9999「检索缓存已关闭（ai.kb.retrieval.cache.enabled=false）」。

审计 `audit/CacheAuditPublisher.java`：`tool_name=kb-retrieval-cache`，
事件 `INVALIDATE_SPACE` / `INVALIDATE_ALL` / `PREHEAT_SUBMIT` / `PREHEAT_FAILED`，
输入摘要含 `event=..,kbId=..`，traceId `cache-invalidate-<ts>` / `cache-clear-<ts>` / `cache-preheat-<ts>`。

## 8. 配置（18 键，Nacos 热刷新）

`config/RetrievalCacheProperties.java`（`@ConfigurationProperties("ai.kb.retrieval.cache")`）+
`config/RetrievalCacheEnvironmentPostProcessor.java`（order=`HIGHEST_PRECEDENCE+34`，env `AI_KB_RETRIEVAL_CACHE_*`）。
详见 `docs/nacos-container-guide.md` §24。关键默认值：enabled=true、l1=true、l2=true、cache-reranked=true、
l1-ttl=30s、l2-ttl=300s、key-prefix=`kb:retrieval:`、max-result-size=20、long-query-max-chars=200、mq-enabled=true、preheat-enabled=true。

**默认值踩坑**：`cache-reranked` 的 Java 默认是 true，但 `application.yml` 初版写成 `false`；
而 P8 默认 rerank=true → 装饰器启动即「跳过缓存」，功能形同关闭。已把 yml 默认改回 true（与属性默认一致）。

## 9. 禁用场景与局限

1. `rag.call-mode=remote`（rag-service 独立进程）无缓存：切面所在 rag-kb 不在该进程。
2. 多租户共享进程时缓存内存占用随「空间数 × 问句数 × 参数组合」增长，受 `l1-max-entries` 与 TTL 约束。
3. 缓存的是「检索结果元数据」，文档内容变更必须依赖失效事件；直接改库（绕过服务层）不会失效。
4. 重排模型热变更后旧缓存仍在 TTL 内（可用 `cache-reranked=false` 或手动清空规避）。
5. 水合依赖 BM25 内存与 Milvus 反查，BM25 未加载（冷启动进程内索引未恢复）时退化为 Milvus 反查。
6. 预热是「尽力而为」：无命中的 query 计失败，不影响其它 query。

## 10. 回滚

1. 软回滚（优先）：Nacos `ai.kb.retrieval.cache.enabled=false` → 装饰器 bypass，检索行为回退 P19（免重启，实测）。
2. 配置复原：`scripts/rag-retrieval-mode.ps1 -Mode reset`（或 Nacos 恢复 252 字节基线）。
3. 代码回滚：`git revert <本次 commit>` → 回 4dfba8d；无新增 DB 表、无数据迁移负担。
4. 缓存清理（可选）：Redis `SCAN` + `DEL` 匹配 `kb:retrieval:*`（或调用 `/invalidate-all`）。

## 11. 实测证据摘要（2026-11-22）

| 门禁 | 证据 |
|---|---|
| ① 命中隔离 | 首次 `未命中已回源并写缓存 ... 检索6038ms` → 二次 `L1 命中 ... 耗时88ms`；topK 20→6 后 paramSig `f76bc54f8303`→`2e66176ddd21`；bob 与 alice 同问句 key 不同 |
| ② 自动失效 | 覆盖上传 `DOC_OVERWRITE ... L1=1 L2=1`，随后 `未命中已回源 ... 检索490ms`；回收站/恢复/回滚/导入成功/空间停用均产生事件与失效 |
| ③ 多级联动 | L1 过期 → `L2 命中 41ms`；重启进程 → 先 L2 命中再 L1 命中；`l1-enabled=false` → L2 命中；L1/L2 全关 → `未命中已回源（L1/L2 均已关闭，未写缓存）` |
| ④ 预热 | `taskId=ph-c20b15f2 total=2 ok=2 fail=0 state=DONE`；重复预热同 query → `L1 命中 耗时1ms`；metrics `preheatSuccess=2` |
| ⑤ 指标/管理 | status 返回 l1Hits/l2Hits/misses/skipped/invalidations/writes/hitRate；`/invalidate` removedKeys=2、`/invalidate-all` removedKeys=14 且剩余 key=0；READER 调用被拒 `需要 ADMIN，当前 READER`（code 1003） |
| ⑥ 灰度/回归 | 热生效 skipped 0→2（长 query + 黑名单）、`max-result-size=1` 时同 query 两次均未写缓存；`enabled=false` 后无任何缓存日志且计数不变；728 单测全绿；E2E 10/10 |
| ⑦ 审计 | `toolName=kb-retrieval-cache` 6 条：INVALIDATE_ALL / INVALIDATE_SPACE / PREHEAT_SUBMIT×3 / PREHEAT_FAILED，均带 kbId + traceId |

## 12. 交付物清单

| # | 交付物 | 落点 |
|---|---|---|
| 1 | 装饰器 + key 生成器 | `backend/rag-kb/src/main/java/com/rag/kb/retrieval/cache/{RetrievalCacheDecorator,RetrievalCacheKeyGenerator}.java` |
| 2 | L1/L2 实现 | `.../cache/impl/{CaffeineLocalCache,RedisDistributedCache}.java` |
| 3 | 失效事件 + MQ 消费 | `.../cache/event/{RetrievalCacheInvalidEvent,CacheInvalidationPublisher}.java`、`.../cache/consumer/CacheInvalidConsumer.java` |
| 4 | 预热服务 | `.../cache/preheat/RetrievalPreheatService.java` |
| 5 | 管理 Controller | `backend/gateway-service/src/main/java/com/rag/gateway/kb/KbRetrievalCacheController.java` |
| 6 | 指标 | `.../cache/metric/RetrievalCacheMetrics.java` |
| 7 | 配置 + EPP | `backend/rag-kb/src/main/java/com/rag/kb/config/{RetrievalCacheProperties,RetrievalCacheEnvironmentPostProcessor,RetrievalCacheConfiguration}.java` |
| 8 | 权限注解复用 | `@RequireKbRole`（P19 `KbRbacAspect`） |
| 9 | 单测 47 例 | `backend/rag-kb/src/test/java/com/rag/kb/retrieval/cache/**` |
| 10 | ADR | 本文件 |
| 11 | 文档 | `docs/nacos-container-guide.md` §24、`SESSION_STATE.md` |

## 13. 存量文件改动（全部为新增方法/参数，无业务逻辑改写）

| 文件 | 改动 |
|---|---|
| `backend/rag-service/src/main/java/com/rag/rag/retrieve/Bm25Index.java` | 新增 `chunkOf(docId,chunkIndex)`（水合用） |
| `backend/rag-service/src/main/java/com/rag/rag/vector/MilvusVectorStore.java` | 新增 `queryChunksByDocIds(Collection<Long>)`（水合反查） |
| `backend/common-core/src/main/java/com/rag/common/repository/DocumentRepository.java` | 新增 `findDistinctKbIdsByDocIdIn`、`findDocIdsByKbIdAndDeletedAtIsNull` |
| `backend/rag-kb/src/main/java/com/rag/kb/recycle/KbDocRecycleService.java` | 5 处失效埋点（setter 注入，可缺省） |
| `backend/rag-kb/src/main/java/com/rag/kb/pipeline/ImportTaskProcessor.java` | SUCCESS 失效埋点 |
| `backend/rag-kb/src/main/java/com/rag/kb/space/KbSpaceService.java` | 停用/删除空间失效埋点 |
| `backend/rag-kb/src/main/java/com/rag/kb/config/KbImportConfiguration.java`、`.../mq/consumer/ImportDocumentConsumer.java`、`.../pipeline/KbImportPipelineService.java` | 加 `@Qualifier` 消歧（P20 新增 RabbitTemplate/MessageConverter 后二义） |
| `backend/gateway-service/src/main/resources/application.yml` | P17/P18 `kb:` 缩进缺陷修正（原 4 空格导致 `ai.kb.*` 从未从 yml 生效）+ P20 18 键 |