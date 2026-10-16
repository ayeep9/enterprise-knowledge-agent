# P1 上线前三项落地报告（2026-10-15）

> 对应 [`review-report.md`](review-report.md) 第三节 P1 三项：① 身份认证收敛；② 上传校验；③ 审批并发 CAS。
> 范围纪律：只做这三项，未引入 LangChain4j / Spring AI，未改冻结端口与既有契约结构。

---

## 一、P1 验收摘要（每项实测结果）

### 项 1 身份认证收敛 —— ✅ 全部实测通过

| 验证点 | 实测结果 |
|---|---|
| `POST /api/auth/login` | `code=0`，返回 64 位 hex token（SecureRandom 32B），Redis key `auth:token:{token}` → userId，TTL 24h |
| 带 `X-Auth-Token` 访问 `/api/docs`、`/api/approvals/pending`（不带 `?userId=`） | `code=0`，身份由服务端解析 |
| 无 token 无兼容头访问 `/api/docs` | **HTTP 401**，body `{"code":1002,"message":"未携带 X-Auth-Token（演示兼容头 X-User-Id 已废弃）","data":null}` |
| 伪造 token（`X-Auth-Token: forgedtoken123`） | **HTTP 401**，body `code=1005`（认证令牌已过期或不存在） |
| `X-User-Id` 单头访问（deprecated 回退） | `HTTP 200` 可用，后端日志打 warn：`使用 @Deprecated 兼容头 X-User-Id=alice 访问 ...` |
| `POST /api/auth/logout` | `code=0, data.loggedOut=true`；同一 token 再访问立即 401 |
| `GET /api/auth/me` | `code=0`，返回 `{userId, displayName, role}` |
| 客户端 `?userId=` / body `userId` 入口 | 已从全部 Controller/DTO 移除（详见改动清单） |

### 项 2 上传校验 —— ✅ 全部实测通过

| 验证点 | 实测结果 |
|---|---|
| 合法 `员工手册.txt` 上传 | `code=0`，docId=12，`status=PROCESSED`，chunkCount=2，ownerId=alice |
| **伪装扩展名**（把 `员工手册.txt` 复制为 `fake.pdf` 上传） | **`code=2005`** FILE_TYPE_MISMATCH：`声明扩展名 .pdf，但内容实际为 text/plain`（Tika 字节嗅探） |
| 空文件（0 字节）上传 | **`code=2007`** FILE_EMPTY |
| 扩展名白名单（pdf/txt/md/doc/docx，`rag.upload.allowed-extensions`） | 单测覆盖 `.exe` → `code=2004` FILE_TYPE_NOT_ALLOWED |
| 超 50MB | 单测覆盖（`rag.upload.max-file-size-bytes=10` 时 20B 文件 → `code=2006`）；运行时由 spring multipart 50MB 上限先行拦截 |

### 项 3 审批并发 CAS —— ✅ 全部实测通过

| 验证点 | 实测结果 |
|---|---|
| 高危提问生成 PENDING 审批单 | chat 走通：`审批单 id=6, action=delete_doc, target=doc#12` |
| 第一次 approve | `code=0, status=APPROVED`，高危工具真实执行（doc#12 全链路清理） |
| **同一单第二次 approve** | **`code=3003`** APPROVAL_STATE_CHANGED：`审批单状态已变更，可能是并发审批或重复操作: 审批单当前状态: APPROVED` |
| 并发抢锁（单测模拟 CAS affectedRows=0） | approve/reject 两路均抛 3003，且**不执行高危工具、不写会话消息** |
| 既有 HITL 闭环（approve 恢复 / reject 终止） | 既有 4 个审批单测不回归 |

### 既有链路不回归 —— ✅

- `mvn clean package`：**Tests run: 80, Failures: 0, Errors: 0**（原 66 + 新增 14）。
- 健康检查：`GET /api/health` → `status=UP`，mysql/redis/milvus/minio/ollama 五项全 UP。
- 知识库问答链路：带 token 跑 `请假的流程是什么？`（sessionId=10），召回 5 片 docIds=[11,9,3,1]，
  端到端生成 `code=0, tokens=2357, latencyMs≈45s`，答案基于知识库（OA 三步流程）。
  > 注：本次运行用**运行时参数** `--rag.llm.model=qwen3-4b:latest` 覆盖了一次模型名做端到端验证；
  > 原因见「环境漂移说明」——与 P1 代码无关，application.yml 未改。

---

## 二、改动文件清单

### 新增（8 个）

| 文件 | 作用 |
|---|---|
| `config/AuthProperties.java` | `rag.auth.*`：token key 前缀 `auth:token:`、TTL 24h |
| `config/UploadProperties.java` | `rag.upload.*`：白名单、50MB 上限 |
| `dto/request/LoginRequest.java` | `{userId, password?}` |
| `dto/response/LoginResult.java` | `{token, userId, displayName}` |
| `service/auth/AuthService.java` | 登录签发/Redis 存 token、resolveUserId、logout、me |
| `controller/AuthController.java` | `/api/auth/login`、`/logout`、`/me` |
| `service/doc/UploadValidator.java` | 空/大小/扩展名白名单/Tika MIME 双检 |
| 测试 3 个：`AuthServiceTest`(6)、`UploadValidatorTest`(6)、`HumanApprovalServiceTest` 内新增 CAS 冲突 2 例 | 见下 |

### 修改（12 个）

| 文件 | 改动 |
|---|---|
| `common/ErrorCode.java` | 新增 1004 TOKEN_INVALID、1005 TOKEN_EXPIRED、2004 FILE_TYPE_NOT_ALLOWED、2005 FILE_TYPE_MISMATCH、2006 FILE_TOO_LARGE、2007 FILE_EMPTY、3003 APPROVAL_STATE_CHANGED |
| `context/UserContextFilter.java` | 重写：白名单放行；`X-Auth-Token` 优先（Redis 解析，失败直接写 HTTP 401 JSON）；`X-User-Id` deprecated 回退 + warn；两者皆无 → 401(1002)；finally 清理 ThreadLocal（语义保留） |
| `context/UserContext.java` | 仅类注释更新（解析优先级说明），行为不变 |
| `controller/DocController.java` | list/delete **移除 `?userId=`**；upload 身份取 UserContext |
| `controller/SessionController.java` | create 不再读 body.userId；list/messages/delete **移除 `?userId=`** |
| `controller/ApprovalController.java` | pending **移除 `?userId=`**；approve/reject 审批人取 UserContext（忽略 body.userId） |
| `dto/request/CreateSessionRequest.java` | **删除 userId 字段**，仅留 title |
| `dto/request/ApproveRequest.java` / `RejectRequest.java` | userId 标注 `@Deprecated`（保留仅防老客户端反序列化报错，服务端忽略） |
| `entity/ApprovalEntity.java` | 新增 `@Version private Long version`（JPA 乐观锁） |
| `repository/ApprovalRepository.java` | 新增 `casResolvePENDING(...)`（`@Modifying`：`UPDATE ... WHERE status='PENDING'`）与 `updateReason(...)` |
| `service/agent/HumanApprovalService.java` | approve/reject 在副作用前做 CAS 抢锁（affectedRows=0 → 3003）；非 PENDING 快速失败改抛 3003；去掉裸 `repo.save(e)`，失败原因走 `updateReason` |
| `service/doc/DocService.java` | upload 入口先调 `UploadValidator.validate()`（校验不过不落库/不写 MinIO），复用字节写 MinIO |
| `resources/application.yml` | 新增 `rag.auth.*`、`rag.upload.*`（token-key-prefix 含冒号已加引号） |
| `resources/static/js/app.js` | 移除全部 `?userId=` 查询参数与 body 里的 userId；保留 X-User-Id 头（deprecated 兼容） |

> 未动：pom.xml（Tika 3.3.1 已在依赖内，未引入任何新依赖）、端口、66 个既有测试的断言语义。

---

## 三、新增/变更接口

### 3.1 新增：认证

#### `POST /api/auth/login`（免认证）

```bash
curl.exe -X POST http://localhost:18080/api/auth/login ^
  -H "Content-Type: application/json" ^
  -d "{\"userId\":\"alice\"}"
```

响应：

```json
{ "code": 0, "message": "ok",
  "data": { "token": "3ea9d2475a94…(64位hex)", "userId": "alice", "displayName": "爱丽丝" } }
```

> password 字段演示可省略/忽略（users 表无密码列；生产需 BCrypt 校验）。

#### `POST /api/auth/logout`（需 token）

```bash
curl.exe -X POST http://localhost:18080/api/auth/logout -H "X-Auth-Token: <token>"
# {"code":0,"message":"ok","data":{"loggedOut":true}}
```

#### `GET /api/auth/me`（需 token）

```json
{ "code": 0, "data": { "userId": "alice", "displayName": "爱丽丝", "role": "ADMIN" } }
```

### 3.2 变更：受保护端点统一认证头

- 所有「当前用户」接口：优先 `X-Auth-Token: <token>`；deprecated 兼容 `X-User-Id: alice`。
- 认证失败：**HTTP 401** + `ApiResponse` JSON（code 1002/1004/1005）。

| 端点 | 变更前 | 变更后 |
|---|---|---|
| `GET /api/docs` | `?userId=` 可选 | **删除参数**，身份取认证上下文 |
| `DELETE /api/docs/{docId}` | `?userId=` 可选 | **删除参数** |
| `POST /api/sessions` | body `{userId, title?}` | body `{title?}`（userId 不再接受） |
| `GET /api/sessions`、`GET /api/sessions/{id}/messages`、`DELETE /api/sessions/{id}` | `?userId=` 可选 | **删除参数** |
| `GET /api/approvals/pending` | `?userId=alice` | **删除参数**：现在是裸 `GET /api/approvals/pending`（身份从头解析） |
| `POST /api/approvals/{id}/approve` | body `{userId, note?}` | body `{note?}`（userId @Deprecated 忽略） |
| `POST /api/approvals/{id}/reject` | body `{userId, reason}` | body `{reason}`（userId @Deprecated 忽略） |

### 3.3 变更：审批重复/并发

重复 approve/reject（或并发被抢先）→ `code=3003`：

```json
{ "code": 3003, "message": "审批单状态已变更，可能是并发审批或重复操作: 审批单当前状态: APPROVED", "data": null }
```

### 3.4 变更：上传校验错误码

| code | 常量 | 触发 |
|---|---|---|
| 2004 | FILE_TYPE_NOT_ALLOWED | 扩展名不在白名单 |
| 2005 | FILE_TYPE_MISMATCH | Tika 嗅探内容与扩展名不符（实测 fake.pdf=text/plain 被拒） |
| 2006 | FILE_TOO_LARGE | 超 50MB |
| 2007 | FILE_EMPTY | 空文件 |

---

## 四、运行时验证 curl 留档（实测命令）

```powershell
# 1) 登录拿 token
curl.exe -X POST http://localhost:18080/api/auth/login -H "Content-Type: application/json" -d "{\"userId\":\"alice\"}"

# 2) 带 token 访问（不再带 ?userId=）
curl.exe http://localhost:18080/api/docs -H "X-Auth-Token: <token>"
curl.exe http://localhost:18080/api/approvals/pending -H "X-Auth-Token: <token>"

# 3) 无 token → 401
curl.exe -i http://localhost:18080/api/docs
# HTTP/1.1 401  {"code":1002,...}

# 4) deprecated 兼容头仍可用
curl.exe http://localhost:18080/api/docs -H "X-User-Id: alice"

# 5) 伪装扩展名被拒
curl.exe -H "X-Auth-Token: <token>" -F "file=@fake.pdf" http://localhost:18080/api/docs/upload
# {"code":2005,...}

# 6) 同一 PENDING 单连续 approve 两次
curl.exe -X POST -H "X-Auth-Token: <token>" -H "Content-Type: application/json" -d "{}" http://localhost:18080/api/approvals/6/approve
# 第一次 {"code":0,"data":{"status":"APPROVED",...}}
# 第二次 {"code":3003,...}
```

---

## 五、X-User-Id deprecated 说明

- `X-User-Id` 作为**兼容回退**保留：仅当 `X-Auth-Token` 缺失时生效，每次访问打 warn 日志。
- 代码中 `ApproveRequest.userId` / `RejectRequest.userId` 字段保留但标注 `@Deprecated`，服务端一律忽略；`CreateSessionRequest.userId` 字段已删除。
- 前端 `static/js/app.js` 仍自动注入 `X-User-Id`（demo 登录态不变），后续接 `/api/auth/login` 换 token 即可完成迁移。
- 生产推荐写法（Prod）：彻底删除回退分支，只认 JWT/OAuth2。

## 六、构建与产物

| 项 | 值 |
|---|---|
| 构建 | `cd backend; mvn clean package` → **BUILD SUCCESS** |
| 测试 | **Tests run: 80, Failures: 0, Errors: 0, Skipped: 0**（原 66 + 新增 14：AuthService 6、UploadValidator 6、审批 CAS 冲突 2） |
| jar | `backend/target/rag-agent-backend-1.0.0.jar`，159,299,452 字节，时间戳 **2026-10-15 16:33:07** |
| 运行 | 日志 `logs/prod-p1-backend.log`，**PID 23628**，18080 健康 UP |

## 七、环境漂移说明（已对齐 ✅）

- 本地 Ollama 当前模型列表为 `qwen3-8b / qwen3-4b / bge-m3`（2026-10-15 16:15–16:19 拉入），
  原冻结配置 `rag.llm.model=qwen2.5-3b-instruct` 已被移除，默认配置重启即 LLM 404。
- **2026-10-15 已完成基线对齐**：`application.yml` 的 `rag.llm.model` 改为 `qwen3-4b:latest`
  （注释中记录漂移原委；生产推荐模型名放环境变量/配置中心）。
- 对齐后无 override 启动实测：登录 alice → 带 token 问「请假的流程是什么？」
  `code=0, tokens=2126, latencyMs≈23s`，答案基于知识库；不再需要任何运行时 `--rag.llm.model` 覆盖。
