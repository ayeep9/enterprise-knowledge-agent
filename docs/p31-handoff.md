# P31 阶段性交接（SLO 管控 / 慢查询隔离 / 热点熔断 / 优先级 / 大盘）

> 状态时间：2026-11-27 13:20（Asia/Shanghai）　分支：`feature/springai-alibaba-agent-main`　基线 HEAD：`fdfcc50` → P31 提交 `1db53a5`
> 结论：**P31 全部交付完成**——代码/V18/1186 单测/门禁①–⑦/双引擎 E2E/文档全部落地并推送；本文档保留为交接与复现记录（历史阶段性内容已更新为终态）。

## 1. 当前状态总览

| 项 | 状态 | 说明 |
|---|---|---|
| 主代码 | ✅ 完成并编译通过 | 26 个新文件 + 8 个改造文件，见 §3 |
| Flyway V18 | ✅ 已应用 | `rag_slow_query_sample` 表 + 3 索引已在 `rag_agent` 库 |
| SLO 单测 | ✅ 48/48 绿 | `mvn -B -o -pl gateway-service -am "-Dtest=com.rag.gateway.slo.*Test" "-Dsurefire.failIfNoSpecifiedTests=false" test` |
| 全量单测 | ✅ 1186 全绿 | common 76 / ai-bridge 85 / agent-toolkit 146 / rag-service 189 / rag-kb 377 / agent-service 125 / gateway 188（基线 1138 + 48） |
| 门禁①–⑥ | ✅ 已实测 | 证据见 §5，原始 JSON 在 `logs/p31-gate-*.json` |
| 门禁⑦ 回归 | ✅ | 全量 1186；双引擎 E2E 各 10/10；e2e-demo 9/10（天气外网超时） |
| 文档 | ✅ | ADR-23 §11.1 与 `docs/slo-operations.md` §9 已填实测证据 |
| Git | ✅ | 代码提交 `1db53a5`（42 files，+4201/−111）+ 文档提交，已 push feature 分支；main 未动 |
| 运行态 | 运行中 | 网关 pid 17120（18180 健康 UP），7 个容器 healthy，Ollama 正常 |

## 2. 分支与基线

- 分支：`feature/springai-alibaba-agent-main`（口令指定基线 `29c109b`，实际 HEAD `fdfcc50`，差异仅为 P30 文档收尾提交）
- `main`：`b65c475`，本地/远端均未改动（红线）
- 前置能力：P27 可观测、P28 模型路由、P30 多租户/脱敏/配额/审计

## 3. 已落地代码清单

### 3.1 新增（gateway `com.rag.gateway.slo`）
```
SloProperties.java               # rag.slo 全量配置（defaults/engines/tenants/kbs/models/pool/hotkey/slowSample/priority）
SloRuleEvaluator.java            # engine<tenant<kb<model 覆盖合并，source 串记录来源
SloWindowStats.java              # 滑动窗口 P95/P99/错误率/慢占比 + QPS 固定窗口
SloMetrics.java                  # rag.slo.breach / rag.slo.request.duration / rag.slow.query / rag.hotkey.trigger / 池 Gauge
SloRequestContext.java           # 单请求上下文（tenant/kb/priority/pool/thread/breach/engine/model）
PriorityThreadPoolExecutor.java  # PriorityBlockingQueue + 动态并发/队列 + 线程名 slo-<pool>-<n>
SloThreadPoolManager.java        # normal/slow 双池 + 池 Gauge + Future 提交
SloPriorityService.java          # tenantRole→优先级 0/1/2（Caffeine 5min）+ requirePlatformAdmin
HotKeyDetector.java              # Caffeine 本地 + Redis 窗口取 max（修复双计）
SloHotkeyBypassCache.java        # 旁路缓存兜底（tenant|user|query）
SlowQueryRegistry.java           # 慢问题登记（同 query 二次起走慢池）
SlowQuerySampler.java            # 有界队列异步落库 + 线程栈快照
SloExecutionService.java         # 热点/旁路、慢池路由、超时 1015、饱和 1012/直通、回填 engine/model
SloGatewayFilter.java            # @Order(HIGHEST_PRECEDENCE+20)，QPS 429/1013，finally 记账+采样+breach
SloAdminService.java             # overview/slowQueries/replay/hotkeys/rules（JdbcTemplate 显式 tenant 条件）
SloController.java               # /api/slo/{overview,slow-query/list,slow-query/replay,hotkey/list,rules,pool}
SloAlertEvaluator.java           # @Scheduled 15s → SLO_P95_BREACH/ERROR_RATE/SLOW_RATIO/HOTKEY_STORM/POOL_SATURATION → P25 工单
SloConfigRefresher.java          # EnvironmentChangeEvent → 新建实例绑定后整拷（修复撤回配置残留）
```

### 3.2 新增（common-core / 迁移 / 测试）
```
backend/common-core/src/main/java/com/rag/common/entity/SlowQuerySampleEntity.java
backend/common-core/src/main/java/com/rag/common/repository/SlowQuerySampleRepository.java
backend/gateway-service/src/main/resources/db/migration/V18__slo_slow_query_sample.sql
backend/gateway-service/src/test/java/com/rag/gateway/slo/*.java（11 个测试类，48 例）
docs/adr/ADR-23-slo-and-slow-query-isolation.md
docs/slo-operations.md
```

### 3.3 改造
```
backend/common-core/src/main/java/com/rag/common/ErrorCode.java              # 1012–1016
backend/common-core/src/main/java/com/rag/common/GlobalExceptionHandler.java # 1012/13/14→429、1015→504、1016→403
backend/common-core/src/main/java/com/rag/common/context/UserContext.java    # currentUserIdOrNull/restore
backend/common-core/src/main/java/com/rag/common/tenant/TenantContext.java   # currentStateOrNull/restore
backend/gateway-service/pom.xml                                              # caffeine
backend/gateway-service/src/main/java/com/rag/gateway/controller/ChatController.java  # 注入 SloExecutionService + 回写 X-Slo-* 响应头
backend/gateway-service/src/main/resources/application.yml                   # rag.slo 块（rag 根下，2 空格缩进）
backend/agent-service/src/main/java/com/rag/agent/engine/AgentFacade.java    # ENGINE detail 追加 model
README.md / docs/nacos-container-guide.md                                    # P31 章节 / §35
```

## 4. 数据库现状（`rag_agent`，root 密码 `rag_root_2026`）

- `rag_slow_query_sample`：已清空（验收时 36 行测试样本已按交付要求清除）
- `sessions`：门禁测试会话 277–296 已删除（含回放会话），当前总数 269（回到 P30 基线）
- `rag_alarm_ticket`：门禁产生的 ticket_id 36–61 共 25 条已删除，当前无 P31 残留工单
- `flyway_schema_history`：version 18 success

交付时已执行（保留备查）：
```sql
DELETE FROM rag_slow_query_sample;
DELETE FROM rag_alarm_ticket WHERE ticket_id >= 36;
DELETE FROM chat_messages WHERE session_id BETWEEN 277 AND 291;
DELETE FROM tool_records WHERE session_id BETWEEN 277 AND 291;
DELETE FROM sessions WHERE session_id BETWEEN 277 AND 291;
```

## 5. 门禁实测证据（已取）

| 门禁 | 结论 | 证据摘要 |
|---|---|---|
| ① 多维阈值 + 热刷新 | ✅ | `logs/p31-gate-f.json`：`/api/slo/rules` 同时读回 `tenants.tenant-default.p95Ms=3000`、`kbs.kb-alice.p95Ms=500`、`models.sa-main.p99Ms=9000`、`engines.self-built.qps=5`；Nacos 改阈值后 rules 立即变化，pid 21620→21620 未重启 |
| ② 快慢池隔离 | ✅ | 同一 query 首跳 `pool=normal thread=slo-normal-1`，第二次 `pool=slow thread=slo-slow-1`；`rag_slo_pool_active/queue{pool=normal|slow}` 可观测 |
| ③ 热点熔断 | ✅ | threshold=2：首跳 normal，第二跳 `pool=bypass steps=BYPASS breach=HOTKEY_BYPASS code=0`；`rag_hotkey_trigger_total{key_type="query",tenant_id="tenant-default"} 1.0` |
| ④ 优先级调度 | ✅ | QPS=1 时并发得 429/1013；pool 1/1 下 4 并发（alice prio0 + 3×bob prio2）：2×200、2×**429 code=1012 breach=PRIORITY_REJECTED**；`rag_slo_breach_total{reason="PRIORITY"} 2.0` |
| ⑤ 慢采样 + 回放 | ✅ | 采样 list total=28（后累计 36）；平台超管回放 200 且 `replay_count` +1；bob 回放 403/1009；高危「删除文档 3」403/**1016**；手机号样本回显 `138****5678` |
| ⑥ 存量兼容 | ✅ | carol（tenant-b）list total=0、跨租户 chat 403/1009；ENGINE detail `model=sa-main/sa-backup`；`rag_slo_request_duration_seconds_count` 标签含 tenant/engine/model/priority/slow_flag/hotkey_flag |
| ⑦ 回归稳定 | ✅ | 全量 1186 全绿；双引擎 E2E 各 10/10（pid 17120 不变）；e2e-demo 9/10（Open-Meteo 12s 超时，外网不可达） |

## 6. 接续步骤（历史记录：交付时已全部执行完毕，保留供复现）

1. **全量单测**：`cd backend; mvn -B -o test` → 期望 **1186**（基线 1138 + 48；gateway 188）。
2. **重建并启动网关**（jar 被运行进程锁定，必须先停）：
   ```powershell
   $p=(Get-NetTCPConnection -State Listen -LocalPort 18180).OwningProcess; Stop-Process -Id $p -Force
   cd backend; mvn -B -o -pl gateway-service -am "-DskipTests" package
   cd gateway-service; java -jar target\gateway-service-1.0.0.jar *> ..\..\logs\p31-gateway.log
   ```
3. **双引擎 E2E**：`pwsh -File scripts/e2e-agent-engine.ps1 -Engine spring-ai-alibaba -SkipDemo` 与 `-Engine self-built -SkipDemo` 各 10/10；再跑 `scripts/e2e-demo.ps1`（天气依赖外网，失败可标注）。
4. **证据回填**：`docs/adr/ADR-23-slo-and-slow-query-isolation.md` §11.1、`docs/slo-operations.md` §9（把 §5 表格与原始 JSON 路径写入）。
5. **SESSION_STATE.md**：头部摘要 + 末尾 P31 章节 + 测试基线改 1186。
6. **清理**：§4 的 SQL；恢复 Nacos 为基线（`logs/nacos-backup-p31.yaml` 已是 P30 基线，无 `rag.slo` 块；已实测撤回后 rules 回落默认 3000/200/pool 32，pid 不变）；删 `logs/p31-*.ps1`、`logs/p31-tokens.json`、`logs/p31-inspect*.sql`（logs 已 gitignore，删除只为整洁）。
7. **提交推送**（仅 feature 分支）：
   ```
   git add -A
   git commit -m "P31: SLO多维阈值/快慢池隔离/热点熔断/优先级队列/慢查询采样回放/告警联动(V18,1186单测,门禁①-⑦)"
   git push origin feature/springai-alibaba-agent-main
   ```
8. **交付回执**：按口令模板输出（门禁表、测试、Git、交付物、回滚、偏差）。

## 7. 回滚（终态验证：`git revert 1db53a5` 可回到 P30 基线）

1. 软回滚：Nacos `rag.slo.enabled=false`（SLO 拦截/热点/池隔离全部失效，回 P30 行为）
2. 局部：`rag.slo.hotkey.enabled=false` / `rag.slo.slow-sample.enabled=false`
3. 代码：`git revert <P31 commit>`
4. 数据：`TRUNCATE rag_slow_query_sample`（不影响业务表）

## 8. 踩坑速查（P31 新增）

1. **application.yml 缩进**：`rag.slo` 必须在 `rag` 根下（2 空格），曾误插到 `rag.tenant` 下导致 `defaults` 全 null。
2. **Nacos 追加配置**：直接 `$cfg + "\n" + $block` 会产生第二个 `rag:` → SnakeYAML DuplicateKey，整份配置被忽略；必须 `[regex]::Replace($cfg,"rag:`r?`n",...)` 合并进已有映射。
3. **响应头取证**：过滤器 `finally` 里 `response.isCommitted()` 已为 true，`X-Slo-*` 会被吞；改为 `ChatController` 在方法返回前写入。
4. **PowerShell 函数名冲突**：`H` 与别名 `h`（Get-History）冲突 → 用 `Hdr`。
5. **PS1 大段生成**：JS 单引号数组里含单引号 SQL 会触发 TS 解析错误；先 `tools.write` 落盘再用 `tools.edit` 单行替换，最后跑 `[Parser]::ParseFile` 语法检查。
6. **MySQL 中文**：`docker exec ... mysql -e` 传中文会 mojibake；用 `--default-character-set=utf8mb4` + `CONVERT(0x... USING utf8mb4)`（"删除文档 3"=`0xE588A0E999A4E69687E6A1A32033`）。
7. **HotKeyDetector 双计**：`local + redis绝对值` 会让 threshold=2 首跳即热点 → 改 `Math.max(local, redis)`。
8. **指标命名**：Micrometer 用点号，导出即下划线；口令要求的 `rag_slow_query_total` 对应 builder 名 `rag.slow.query`（曾误用 `rag.slo.slow.query`）。
9. **SloConfigRefresher 合并语义**：Binder 直接绑到单例会保留已删除键 → 新建实例绑定后 `BeanUtils.copyProperties`。
10. **PowerShell 下 `-Dmaven.test.skip=true`** 必须整体加引号，否则被拆成独立参数。

## 9. 环境与脚本

- 网关：`http://127.0.0.1:18180`（当前未启动，按 §6 步骤 2 拉起），健康 `/api/health`（判定 `data.status`）
- 登录：`POST /api/auth/login` body `{userId:"alice",password:"rag123456"}` → `data.token`；请求头 `X-Auth-Token` + `X-Device-Fingerprint`
- 角色：alice=PLATFORM_ADMIN/tenant-default，bob=MEMBER/tenant-default，carol=TENANT_ADMIN/tenant-b
- Nacos：容器 `rag-nacos` `127.0.0.1:18848`（控制台 18849），dataId `rag-gateway.yaml`，group `DEFAULT_GROUP`；发布必须用 `Invoke-WebRequest -Body @{...}`
- 可复用脚本：`logs/p31-gate-{b,c,d,e,f}.ps1`、`logs/p31-restore-nacos.ps1`、`logs/p31-tokens.json`
- 容器：rag-mysql/rag-redis/rag-minio/rag-milvus/rag-rabbitmq/rag-seata/rag-nacos 全部 healthy，仅挂 `rag-agent-net`

## 10. 已知偏差与风险

1. 慢池判定采用「登记式」：同一 query 首次超阈后**下一次**才进慢池（门禁②按此取证），非请求内即时切换。
2. `SloWindowStats` 为单实例内存窗口，多实例部署时按实例各自判定（指标/QPS 亦为实例级）。
3. 回放会真实调用 Agent（产生 LLM 调用与消息），仅平台超管可用，且高危 query 被 1016 拦截。
4. `rag_slow_query_sample` 无自动清理策略，当前依赖手工清理（后续可加定时归档）。
5. `/api/slo/slow-query/list` 的 `traceId` 过滤为精确匹配；早期两条 mojibake 样本仍会被列出（清理后消失）。