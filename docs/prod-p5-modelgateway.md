# P5：ModelGateway LLM/Embedding 网关通用化改造报告

> 日期：2026-10-16 ｜ 基线：Spring Boot 3.5.3 / Java 17 ｜ 单机稳定分支
> 目标：把「硬编码 Ollama 调用」改造为配置驱动的通用 OpenAI 兼容网关，支持 api-key/超时分级/统一异常映射/按 gateway-type 扩展多厂商。

---

## 1. 改动文件清单

| 文件 | 改动 |
|---|---|
| `config/LlmProperties.java` | 新增 gatewayType(=openai-compat)、apiKey(空)、connectTimeoutSeconds(=5)；timeoutSeconds 语义明确为**读取超时**；类默认 model 同步为 qwen3-4b:latest |
| `config/EmbeddingProperties.java` | 同构新增 gatewayType/apiKey/connectTimeoutSeconds；dimension 注释强调与 Milvus 强绑定 |
| `service/llm/OpenAiCompatModelGateway.java` | @ConditionalOnProperty(rag.llm.gateway-type=openai-compat, matchIfMissing)；apiKey 非空加 `Authorization: Bearer`；连接超时(netty)+读超时(block)分离；统一异常映射→LLM_UNAVAILABLE |
| `service/embedding/OpenAiCompatEmbeddingClient.java` | **由 OllamaEmbeddingClient 重命名通用化**；同构 apiKey/超时/异常映射→EMBEDDING_UNAVAILABLE；@ConditionalOnProperty |
| `resources/application.yml` | rag.llm/rag.embedding 增加 gateway-type/api-key(${RAG_LLM_API_KEY:}/${RAG_EMBEDDING_API_KEY:})/connect-timeout-seconds |
| `resources/application-docker.yml` | 同步上述键；修正旧 model=qwen2.5-3b-instruct → qwen3-4b:latest |
| 测试 `OpenAiCompatModelGatewayTest.java`（新，6 用例）、`GatewayPropertiesTest.java`（新，2 用例）、`EmbeddingClientTest.java`（改名引用） |

接口签名（ModelGateway / EmbeddingClient）**不变**；业务层单测继续 mock ModelGateway，零改动。

---

## 2. 构建 / 测试统计
- `mvn clean package` → BUILD SUCCESS
- **Tests run: 143, Failures: 0, Errors: 0**（基线 135 + 新增 8）
  - OpenAiCompatModelGatewayTest(6)：200 解析含 usage、401→LLM_UNAVAILABLE、404→LLM_UNAVAILABLE、连接失败→LLM_UNAVAILABLE、apiKey 非空带 Bearer 头、apiKey 空不带头
  - GatewayPropertiesTest(2)：LLM/Embedding 默认值绑定
- jar：`backend/target/rag-agent-backend-1.0.0.jar`（2026-10-16 16:15 构建）

---

## 3. 冒烟验证记录

| 场景 | 结果 |
|---|---|
| 默认 Ollama 配置（qwen3-4b:latest）e2e | **10/10 PASS**（健康/登录/上传/RAG/天气/高危审批全链路） |
| 配置切换 `--rag.llm.model=qwen3-8b:latest` 重启 | 启动日志确认 `model=qwen3-8b:latest`；e2e **10/10 PASS**（问答/工具/RAG/审批全链路走通）——证明配置驱动换模型无需改代码 |
| 切回 qwen3-4b:latest | e2e **10/10 PASS** |
| 错误 base-url（127.0.0.1:19999） | 启动日志确认 gateway 加载了错误 base-url；RAG 零命中短路未触发 LLM（运行局限见 §5） |
| 模型不存在 `nonexistent-model-xyz` | 运行时 Ollama 返回 HTTP 404 `model not found`，网关日志 `chat/completions HTTP 404` → 统一映射 `BizException(LLM_UNAVAILABLE, "LLM HTTP 404")`，上层子代理优雅降级（实测确认） |
| 错误 api-key | 本地 Ollama 忽略 api-key 无法实测 401；**由 MockWebServer 单测覆盖**（401→LLM_UNAVAILABLE、带/不带 Bearer 头） |

---

## 4. 异常映射表（网关统一 → 上层不区分厂商）

| 触发 | 网关动作 | 错误码 |
|---|---|---|
| HTTP 401/403/404/429/5xx | 记录原始状态码，抛 BizException | LLM_UNAVAILABLE (5004) / EMBEDDING_UNAVAILABLE (5003) |
| 连接失败（ConnectException/SocketException，根因判断） | 记录 base-url，抛 BizException | 同上 |
| 读取超时（block timeout / IllegalStateException 根因） | 抛 BizException | 同上 |
| 空响应 / choices 为空 / embedding 缺 data | 抛 BizException | 同上 |

> reactive WebClient 的 block() 把连接失败/超时包成 RuntimeException，实现里按异常链根因归类，不 catch checked 类型。

---

## 5. 错误码编号差异说明（5003/5004）
任务书原写 EMBEDDING=5003 / LLM=5004，与现库**一致**（ErrorCode 实测：LLM_UNAVAILABLE=5004、EMBEDDING_UNAVAILABLE=5003），**未改动编号**，映射行为保持原状。差异仅在于本批把网关内所有失败路径统一收口到这两个码，不再泄漏原始 WebClient 异常。

---

## 6. 扩展点说明
- 新厂商原生协议：新增 `ModelGateway` 实现 + `@ConditionalOnProperty(name="rag.llm.gateway-type", havingValue="deepseek")`，
  与本默认实现互斥；OpenAI 兼容厂商（DeepSeek/通义/OpenAI）仅改 base-url+api-key 即可，无需新类。
- 切换模型/端点**需重启进程，无热更新**（WebClient 在 @PostConstruct 按 base-url 构建）。
- 待确认/局限：HealthController 的 ollama 探活硬编码为已知项，本批**未改动**（任务书禁止）；
  错误 base-url 的运行时冒烟因 RAG 零命中短路未实际打到 LLM，连接失败路径由单测确定性覆盖。

---

## 7. 运行态
- 后端以默认配置（qwen3-4b:latest）运行，PID **23444**，端口 18080，健康 UP，日志 `logs/prod-p5-backend.log`。
