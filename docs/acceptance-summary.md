# 企业私有知识库 RAG Agent —— 验收汇总

> 验收日期：2026-10-15
> 被测产物：`backend/target/rag-agent-backend-1.0.0.jar`（Spring Boot 合并 jar，前端静态页已打入）
> 依赖栈：docker compose 工程 `rag-agent-prod`；宿主机 Ollama（qwen2.5-3b-instruct + bge-m3）
> 验收方式：独立冒烟 sub-agent 黑盒实测 + 源码只读核对；未修改任何业务代码/配置。

---

## 1. 构建门禁（多轮迭代，逐轮修复后全绿）

| 阶段 | 测试数 | 结果 | 说明 |
|---|---|---|---|
| P1 快照基线 | 46 | BUILD SUCCESS | TextChunker 加 @Autowired 后通过 |
| P2 合入 | 47 | BUILD SUCCESS | 中文城市地理编码 + 天气兜底表后通过 |
| P3 首包 | 59 | **1 failure** | `RagSubAgentTest.zeroHit_returnsRefusalSummary`：零命中未短路，仍带「（无）」调 LLM |
| P3 零命中短路后 | 63 | BUILD SUCCESS | docId 确定性解析（正则提取编号 / 无编号引导） |
| P3 事务修复后 | 66 | BUILD SUCCESS | `DocService.delete` 补 @Transactional；最终交付版本 |

最终交付 jar：159,282,643 字节，构建时间 2026-10-15 15:50:05。

---

## 2. 容器与基础设施隔离验证

`docker compose ps`（工程 `rag-agent-prod`）：

| 容器 | 状态 | 宿主端口 → 容器 |
|---|---|---|
| rag-mysql | Up (healthy) | 13306 → 3306 |
| rag-redis | Up (healthy) | 16379 → 6379（密码 ragredis2026） |
| rag-minio | Up (healthy) | 19000 → 9000（API），19001 → 9001（Console） |
| rag-milvus | Up (healthy) | 19531 → 19530，19092 → 9091（metrics） |

- **命名空间隔离**：`rag-*` 四容器与既有 `kb-redis` / `kb-milvus` 同时 healthy 并存，端口无冲突。
- 健康端点 `GET http://localhost:18080/api/health` 返回五项全 UP：mysql / redis / milvus / minio / ollama。
- 后端启动自动建 MinIO 桶 `rag-docs` 与 Milvus collection `rag_chunks`。

---

## 3. 四阶段冒烟 PASS 汇总

### G1 基线（基础知识库）
| 项 | 结果 |
|---|---|
| 健康检查五项 UP | PASS |
| GET / 返回前端静态页（含对话/知识库/审批/评测 DOM） | PASS |
| 上传 员工手册.txt → PROCESSED，chunkCount>0 | PASS |
| 上传 Employee_Handbook.pdf → PROCESSED（Tika） | PASS |
| 文档可见性隔离：alice 可见 / bob 为 0 | PASS |
| 越权分支：bob 问知识库 → reply 含「未授权」 | PASS |

### G2 聊天链路（ReAct / 子代理）
| 项 | 结果 | 实测 |
|---|---|---|
| #7 请假流程问答 | PASS | 轨迹 QUERY_REWRITE→DECISION(RAG)→SUB_AGENT→ANSWER；tokens>0；命中 docId=[3,1,4] |
| #11 天气工具 | PASS | TOOL_CALL(weather_forecast)，乌鲁木齐 15.1~18.7℃ / 实测回复含城市+温度 |
| #13 混合检索证据 | PASS | HybridRetriever 日志：命中 8 片，BM25:2 / 向量:6 / RRF 融合后 5 |

### G3 审批 / 可观测 / 评测
| 项 | 结果 | 实测 |
|---|---|---|
| RAG 轨迹 DECISION(RAG)→SUB_AGENT→ANSWER | PASS | tokens.total=1319 |
| 高危删除拦截→approve 状态机 | PASS | PENDING→APPROVED，恢复执行 TOOL_CALL/TOOL_RESULT/ANSWER |
| 高危删除拦截→reject | PASS | REJECTED（理由「误操作」），文档保留 |
| GET /api/observability/metrics | PASS | totalRequests/avgLatencyMs/prompt/completion/toolCallCount/badCaseCount 字段齐备 |
| GET /api/badcases | PASS | 正常数组 |
| POST /api/eval/run | PASS | 8 用例全 hit；recall@K=1.0，precision@K=0.292，MRR=0.438，hallucinationRate=0.0 |

### 终验 + E2E
| 项 | 结果 | 实测 |
|---|---|---|
| 高危删除真正落库（docId 解析 + 事务删除） | PASS | docId=8 approve 后 finalAnswer「已彻底删除（MySQL/MinIO/Milvus/BM25/权限均已清理）」，列表消失 |
| `scripts/e2e-demo.ps1` | **8/8 PASS，退出码 0** | health→建会话→上传→RAG→天气→上传一次性→高危删除→approve 全流程断言通过 |

---

## 4. 缺陷修复清单（共 7 个，全部修复并复测）

1. **Milvus 启动崩溃循环**：容器内无 etcd 却连 localhost:2379；环境变量修正为 `ETCD_USE_EMBED=true` 后嵌入 etcd 正常。
2. **TextChunker 构造注入**：两个 public 构造器均无 `@Autowired` 且无无参构造器，Spring 实例化失败；补 `@Autowired`。
3. **ReActLoop 状态机非法迁移**：循环开头已 IDLE→RUNNING，循环内每轮又迁移 RUNNING→RUNNING（迁移表不允许）；改为仅在非 RUNNING 时迁移。
4. **`chat_messages.content` 列长**：实体列被 Hibernate ddl-auto 漂移为 TINYTEXT(255)，长回复报 Data too long；实体改 MEDIUMTEXT 并 ALTER 存量表。
5. **天气工具地理编码**：`weather_forecast` 对「乌鲁木齐」解析失败；加中文 geocoding + 内置 10 城坐标兜底表。
6. **高危删除 docId 解析**：拦截器原先落 `docId=-1` / 错选文档；MainAgent 改为正则提取显式编号，无编号不建审批单并回复「请明确指定文档 ID」引导话术。
7. **删除路径缺事务**：approve 恢复执行 `delete_doc` 报 `No EntityManager with actual transaction...cannot reliably process 'remove'`；`DocService.delete` 补 `@Transactional`。

---

## 5. 如何复现验证

```powershell
# 1) 起依赖栈（项目根目录）
cd D:\C_Userfiles\desktop\DSH\agent
docker compose up -d
docker compose ps   # 4 容器均 healthy

# 2) 启动后端
java -jar backend\target\rag-agent-backend-1.0.0.jar
# 等待 http://localhost:18080/api/health 五项 UP

# 3) 健康
curl.exe http://localhost:18080/api/health -H "X-User-Id: alice"

# 4) 文档上传（multipart）
curl.exe -X POST http://localhost:18080/api/docs/upload -H "X-User-Id: alice" -F "file=@sample-docs\员工手册.txt"

# 5) 聊天（中文请求体用 UTF-8 文件 + curl.exe，避免 PS5.1 编码损坏）
#    先把 {"sessionId":N,"message":"..."} 写成 UTF-8(无 BOM) 文件，再 --data-binary @file

# 6) 高危审批闭环
#    聊天「删除文档 N」→ 拿到审批编号 → POST /api/approvals/{id}/approve {"userId":"alice"}

# 7) 可观测 / 评测
curl.exe http://localhost:18080/api/observability/metrics -H "X-User-Id: alice"
curl.exe http://localhost:18080/api/badcases?limit=20 -H "X-User-Id: alice"
curl.exe -X POST http://localhost:18080/api/eval/run -H "X-User-Id: alice" -H "Content-Type: application/json" --data-binary '{"testSet":"demo"}'

# 8) 一键端到端
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\e2e-demo.ps1
```

---

## 6. 已知限制与生产建议

- **precision@K 偏低（0.292）**：召回命中（recall@K=1.0）但精排排序靠后，当前样本文档仅 6 篇。生产建议引入交叉编码器（bge-reranker-v2）精排，并扩充评测集。
- **BM25 索引为内存态**（`Bm25Index` 用 synchronizedList，仅上传时构建）：后端重启后向量数据在 Milvus 仍在，但 BM25 倒排需重新上传文档才重建——重启后建议对存量文档重传或加启动时从 Milvus 重建索引的任务。
- **Embedding 走本地 Ollama**（`OllamaEmbeddingClient`，模型 bge-m3）：生产可平滑切换为远端 Embedding 服务（改配置 base-url/model）。
- **指标在 JVM 内存用 AtomicLong 聚合**（`MetricsService`）：重启即清零；生产建议落 Prometheus / 时序库。
- **删除为多资源直连删除**（MySQL 元数据 + MinIO 原文件 + Milvus 向量 + BM25 索引 + 权限行）：当前为单事务覆盖关系库部分，MinIO/Milvus 删除失败缺乏补偿。生产建议引入事务性发件箱（outbox）+ 异步补偿删除，保证跨存储最终一致。
- **会话/消息已持久化**：`sessions` 与 `chat_messages`（MEDIUMTEXT）落 MySQL，重启不丢失对话历史（与早期「内存态会话」假设不符，以源码为准）。
- **L2M 模型能力**：qwen2.5-3b 为演示模型，工具调用与改写稳定性有限；生产建议升级更大模型或强化结构化输出约束。
