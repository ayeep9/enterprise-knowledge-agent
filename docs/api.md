# 接口文档（API v1）

> 骨架来自冻结契约 [`design-contract.md`](design-contract.md) §6，字段逐一对照后端真实源码：
> `backend/src/main/java/com/rag/agent/controller/*.java` 与 `dto/request`、`dto/response`。
> 凡契约与实现不一致处，**以真实代码为准**（本文已按代码修正，例如健康检查 `status` 取值、approve 返回结构）。
>
> 基础地址：`http://localhost:18180`（宿主机直跑；2026-10-20 Docker 隔离拆分后由 18080 迁至 18180）。

---

## 0. 通用约定

### 0.1 统一响应包装

所有 JSON 接口返回 `ApiResponse<T>`：

```json
{ "code": 0, "message": "ok", "data": { } }
```

- `code = 0` 成功；`code ≠ 0` 业务失败，`message` 为错误描述，`data` 通常为 `null`。
- SSE 流式接口（`/api/chat/stream`）**不**走该包装，见 §6。

### 0.2 鉴权请求头（P1 变更；R2 阶段B 观察#2 增强）

身份解析优先级（`UserContextFilter`）：

1. **`X-Auth-Token`**（新）：`POST /api/auth/login` 换取的 token；服务端查 Redis（`auth:token:{token}` → **结构化会话 JSON**，含 userId/deviceFingerprint/loginIp/issuedAt/ttlSeconds/pwdEpoch，TTL 24h）。命中即放行；token 无效/过期 → **HTTP 401**（code 1005）。
2. **`X-User-Id`**（`@Deprecated` 兼容头）：token 缺失时回退生效，后端打 warn 日志，取值 `alice` / `bob`。
3. 两者皆无 → **HTTP 401**（code 1002）。

> **R2-B2 设备/IP 绑定**：登录时若请求带 `X-Device-Fingerprint` 头，token 与该指纹强绑定——后续请求指纹不一致 → **HTTP 401**（code 1008 `TOKEN_DEVICE_MISMATCH`）。登录 IP 记录在会话中，IP 漂移默认仅告警放行（`rag.auth.ip-strict=false`）；严格模式 `ip-strict=true` 下 IP 变化也拒绝（同 code 1008）。客户端 IP 优先取 `X-Forwarded-For` 首跳（代理部署注意：直连时该头可伪造）。
>
> **R2-B3 滑动续期**：resolve 成功时若剩余 TTL < `rag.auth.sliding-renewal-threshold-seconds`（默认 6h），自动续回满额 24h。
>
> P1 起**所有接口不再接受 `?userId=` 查询参数，也不再从 body 取 userId**（防止客户端冒名指定身份）；
> 用户身份只能来自上述请求头。详见 [`prod-p1.md`](prod-p1.md)、[`prod-p4b.md`](prod-p4b.md)。

### 0.3 错误码（`common/ErrorCode.java`）

| code | 常量 | message |
|---|---|---|
| 0 | - | ok（成功） |
| 1001 | BAD_REQUEST | 请求参数不合法 |
| 1002 | UNAUTHORIZED | 未登录或用户身份缺失 |
| 1003 | FORBIDDEN | 无权限访问该资源 |
| 1004 | TOKEN_INVALID | 认证令牌无效 |
| 1005 | TOKEN_EXPIRED | 认证令牌已过期或不存在 |
| 1006 | PASSWORD_NOT_SET | 该账号尚未设置密码，请先设置密码（R2-B1） |
| 1007 | AUTH_FAILED | 用户名或密码错误（R2-B1；用户不存在/密码错误同码，不泄露账号是否存在） |
| 1008 | TOKEN_DEVICE_MISMATCH | 登录环境与签发时不一致（设备/IP 不匹配），请重新登录（R2-B2） |
| 2001 | DOC_NOT_FOUND | 文档不存在 |
| 2002 | DOC_PARSE_FAILED | 文档解析失败 |
| 2003 | DOC_UPLOAD_FAILED | 文档上传失败 |
| 2004 | FILE_TYPE_NOT_ALLOWED | 不支持的文件类型 |
| 2005 | FILE_TYPE_MISMATCH | 文件内容与扩展名不符 |
| 2006 | FILE_TOO_LARGE | 文件超过大小限制(50MB) |
| 2007 | FILE_EMPTY | 文件内容为空 |
| 2008 | DOC_SOFT_DELETE_FAILED | 文档软删除(回收站)清理失败，请稍后重试或联系管理员（R2-A1） |
| 2009 | DOC_RESTORE_FAILED | 文档恢复失败，请稍后重试或联系管理员（R2-A1） |
| 2010 | DOC_PURGE_FAILED | 文档彻底删除失败，请稍后重试或联系管理员（R2-A1） |
| 3001 | SESSION_NOT_FOUND | 会话不存在 |
| 3002 | CHAT_FAILED | 问答服务异常 |
| 3003 | APPROVAL_STATE_CHANGED | 审批单状态已变更（并发/重复审批） |
| 3004 | APPROVAL_CONTEXT_LOST | 任务上下文已过期，请重新发起任务（P2 项7，异步执行时 Redis 上下文丢失） |
| 5001 | MILVUS_UNAVAILABLE | 向量库 Milvus 不可用 |
| 5002 | MINIO_UNAVAILABLE | 对象存储 MinIO 不可用 |
| 5003 | EMBEDDING_UNAVAILABLE | Embedding 服务不可用（P5：连接失败/HTTP 4xx/超时/缺 data 统一收口，不区分厂商） |
| 5004 | LLM_UNAVAILABLE | 大模型服务不可用（P5：401/403/404 等 HTTP 错误、连接失败、读取超时、空响应统一收口，日志记原始状态码） |
| 9999 | INTERNAL_ERROR | 服务器内部错误 |

> 注：认证失败由 Filter 直接返回 **HTTP 401** + 上表 JSON body；其余业务异常经 `GlobalExceptionHandler` 以 HTTP 200 + 业务码返回；未命中枚举时 `9999`。

---

## 1. 认证 `/api/auth`（P1 新增；R2 阶段B 增强）

### POST `/api/auth/login`（免认证）

登录：`{userId, password}`——**R2-B1 起 password 必填**，BCrypt 校验 `users.password_hash`。种子用户 `alice` / `bob` 演示默认密码 `rag123456`（DataSeeder 启动 backfill）。

可选请求头 `X-Device-Fingerprint: <设备指纹>`：携带后 token 与该指纹强绑定（见 §0.2）。

```json
{ "userId": "alice", "password": "rag123456" }
```

响应 `data`：

```json
{ "token": "3ea9d2475a94…（64位hex）", "userId": "alice", "displayName": "爱丽丝" }
```

> 错误：缺 `password` → `code=1001`；密码错误 / 用户不存在 → `code=1007`（同码不泄露）；账号未设密码 → `code=1006`。
> token 存 Redis `auth:token:{token}` → 结构化 JSON（含设备指纹/IP/改密纪元），TTL 24h（`rag.auth.token-ttl-hours`）。

### POST `/api/auth/change-password`（需 token，R2-B1 新增）

修改密码。请求头：`X-Auth-Token`（若登录绑定了设备指纹需同时带 `X-Device-Fingerprint`）。

```json
{ "oldPassword": "rag123456", "newPassword": "new-pass-123" }
```

响应：`{"code":0,"data":{"changed":true}}`。改密成功后该用户所有已发 token 即刻失效（改密纪元 +1），需重新登录。`newPassword` 至少 8 位；旧密码错误 → `code=1007`。

### POST `/api/auth/logout`（需 token）

请求头：`X-Auth-Token: <token>`。响应：`{"code":0,"data":{"loggedOut":true}}`。服务端删除 Redis key，旧 token 立即 401。

### GET `/api/auth/me`（需 token）

```json
{ "code": 0, "data": { "userId": "alice", "displayName": "爱丽丝", "role": "ADMIN" } }
```

---

## 2. 健康检查

### GET `/api/health`（免认证）

探测 `mysql / redis / milvus / minio / ollama` 五项依赖，每项独立 try-catch。

- 请求头：无
- 响应 `data`：

```json
{
  "status": "UP",
  "services": {
    "mysql": "UP",
    "redis": "UP",
    "milvus": "UP",
    "minio": "UP",
    "ollama": "UP"
  }
}
```

> 代码实际行为：五项全 UP 时 `status="UP"`，否则 `"DEGRADED"`（不是契约里写死的 `"UP"`）。每项取值 `UP` / `DOWN`。

---

## 3. 文档管理 `/api/docs`（P1 变更）

### POST `/api/docs/upload`

上传文档：**前置校验**（空文件/超 50MB/扩展名白名单 pdf,txt,md,doc,docx/Tika 字节 MIME 双检，详见 prod-p1.md）→ Tika 解析 → 按 500 字/重叠 50 分片 → bge-m3 Embedding → 写 Milvus + MinIO + MySQL（同步完成后 `status=PROCESSED`）。

- Content-Type：`multipart/form-data`
- 表单字段：
  - `file`（**必填**，`@RequestPart("file")`）：文档文件
  - `title`（可选，query/表单参数）：标题
- 请求头：`X-Auth-Token: <token>`（或 deprecated `X-User-Id: alice`）
- 响应 `data`（`DocDTO`）：

```json
{
  "docId": 3,
  "title": "员工手册.txt",
  "filename": "员工手册.txt",
  "status": "PROCESSED",
  "chunkCount": 2,
  "ownerId": "alice",
  "createdAt": "2026-10-14T20:56:05"
}
```

> `status` 取值 `PROCESSING / PROCESSED / FAILED`；本接口同步完成，直接返回 `PROCESSED`。

### GET `/api/docs`

列出文档（按当前认证用户 owner 过滤；**P3 项9 起仅列出未软删文档 `deleted_at IS NULL`，软删文档见 §3.2 回收站**）。

- ~~Query：`userId`~~（P1 已移除，不再接受）
- 请求头：`X-Auth-Token: <token>`
- 响应 `data`：`DocDTO[]`，结构同上：

```json
[
  { "docId": 3, "title": "员工手册.txt", "filename": "员工手册.txt", "status": "PROCESSED", "chunkCount": 2, "ownerId": "alice", "createdAt": "2026-10-14T20:56:05" },
  { "docId": 4, "title": "Employee_Handbook.pdf", "filename": "Employee_Handbook.pdf", "status": "PROCESSED", "chunkCount": 1, "ownerId": "alice", "createdAt": "2026-10-14T20:56:06" }
]
```

### DELETE `/api/docs/{docId}`

删除文档（仅当前认证用户为 owner 时可删）。**P3 项9 起：该端点执行软删除——文档移入回收站（默认保留 7 天），MinIO 原文件保留，Milvus/BM25 检索资源立即移除使文档对检索不可见；彻底删除见 §3.2 `POST /api/recycle/{docId}/purge`。** 经 Agent 聊天触发的删除走人工审批（见 §6），审批通过后同样执行软删除，不再物理删除。

- Path：`docId`
- 响应 `data`：`null`

```json
{ "code": 0, "message": "ok", "data": null }
```

---

## 3.2 回收站 `/api/recycle`（P3 项9 新增）

软删除文档的回收站。全部接口需 `X-Auth-Token`（无 token 返回 401 / code=1002）。软删后文档从 `/api/docs` 与检索结果中消失，但 MySQL 行与 MinIO 对象保留，可在保留期内恢复，或彻底删除（不可恢复）。

### GET `/api/recycle`

列出当前认证用户可见的软删除文档（分页）。

- 请求头：`X-Auth-Token: <token>`
- Query：`page`（默认 0）、`limit`（默认 20）
- 响应 `data`（分页结构 `{ records, total, page, size }`）：

```json
{
  "code": 0, "message": "ok",
  "data": {
    "records": [
      { "docId": 18, "title": "产品手册V3.txt", "filename": "产品手册V3.txt", "status": "PROCESSED",
        "ownerId": "alice", "deletedAt": "2026-10-15T21:34:26", "deletedBy": "alice",
        "deletedReason": "manual" }
    ],
    "total": 1, "page": 0, "size": 20
  }
}
```

### POST `/api/recycle/{docId}/restore`

恢复回收站中的文档：清空 `deleted_at`，从 MinIO 原文件回读并重新解析、embedding、重插 Milvus、重建 BM25 条目；恢复后 `/api/docs` 与检索立即可见。outbox 记 `RESTORE`。

- Path：`docId`（必须为当前用户 owner 且已软删）
- 响应 `data`：`DocDTO`

```json
{ "code": 0, "message": "ok",
  "data": { "docId": 18, "title": "产品手册V3.txt", "status": "PROCESSED", "chunkCount": 2, "ownerId": "alice" } }
```

### POST `/api/recycle/{docId}/purge`

彻底删除（不可恢复）：删除 MinIO 对象 + MySQL 行（含 doc_permission 权限行）+ outbox 记 `PURGE`。执行前文档须处于软删状态。

- Path：`docId`
- 响应 `data`：`null`

```json
{ "code": 0, "message": "ok", "data": null }
```

> 保留期：默认 7 天（`rag.recycle.retention-days=7`）。`rag.recycle.auto-purge-enabled=true`（默认开启）时每日 03:00 定时清理过期软删文档（演示：进程内 @Scheduled；生产推荐：独立运维任务/分布式锁多实例安全）。

---

## 4. 会话 `/api/sessions`（P1 变更）

### POST `/api/sessions`

创建会话。

- 请求头：`Content-Type: application/json`、`X-Auth-Token: <token>`
- 请求体（`CreateSessionRequest`，仅 title 可选）：

```json
{ "title": "员工制度咨询" }
```

> ~~`userId`~~ 字段已移除——会话归属 = 当前认证用户；`title` 缺省「新会话」。

- 响应 `data`（`SessionDTO`）：

```json
{ "sessionId": 3, "title": "员工制度咨询", "userId": "alice", "createdAt": "2026-10-14T20:55:00" }
```

### GET `/api/sessions`

列出当前认证用户的会话。

- ~~Query：`userId`~~（P1 已移除）
- 响应 `data`：`SessionDTO[]`

### GET `/api/sessions/{sessionId}/messages`

列出会话历史消息（校验归属）。

- Path：`sessionId`
- ~~Query：`userId`~~（P1 已移除）
- 响应 `data`（`MessageDTO[]`）：

```json
[
  { "messageId": 11, "role": "user", "content": "请假的流程是什么？", "createdAt": "2026-10-14T20:56:10" },
  { "messageId": 12, "role": "assistant", "content": "员工通过 OA 系统提交请假申请，并按照 OA 系统的流程进行审批。", "createdAt": "2026-10-14T20:56:23" }
]
```

### DELETE `/api/sessions/{sessionId}`

删除会话（校验归属）。

- Path：`sessionId`；~~Query：`userId`~~（P1 已移除）
- 响应 `data`：`null`

---

## 5. 聊天 `/api/chat`

### POST `/api/chat`

同步问答。意图路由 `RAG / WEATHER / CHITCHAT / HIGH_RISK`：

- 请求头：`Content-Type: application/json`、`X-Auth-Token: <token>`（或 deprecated `X-User-Id`）
- 请求体（`ChatRequest`）：

```json
{ "sessionId": 3, "message": "请假的流程是什么？" }
```

- 响应 `data`（`ChatResponse`）：

```json
{
  "reply": "员工通过 OA 系统提交请假申请，并按照 OA 系统的流程进行审批。",
  "traceId": "7f3c2a1b9e4d4a6f",
  "latencyMs": 13472,
  "tokens": { "prompt": 980, "completion": 28, "total": 1008 },
  "agentSteps": [
    { "type": "DECISION", "detail": { "intent": "RAG", "reason": "内部知识类问题，路由 RAG 子代理检索后作答" } },
    { "type": "SUB_AGENT", "detail": { "subAgent": "RAG", "summary": "请假统一走 OA：提交申请→直属主管审批→HR 备案。" } },
    { "type": "ANSWER", "detail": { "mode": "agent" } }
  ],
  "sessionId": 3
}
```

`agentSteps[].type` 取值：`DECISION` / `SUB_AGENT` / `TOOL_CALL` / `TOOL_RESULT` / `ANSWER`（P2 自由 ReAct 路径还会出现 `QUERY_REWRITE`）。

> 高危删除类问题（含「删除/删掉/移除」）不会直接删除，而是挂起审批：`reply` 形如「高危操作需人工审批：删除文档 docId=5（…）。审批编号 7，管理员审批后调用 POST /api/approvals/7/approve 恢复执行。」，见 §6。

### GET `/api/chat/stream`（SSE）

流式问答（实现为先同步跑完整轮次，再回放 step/delta/done）。

- Query：`sessionId`（Long，必填）、`message`（String，必填）
- 请求头：`X-Auth-Token: <token>`（或 deprecated `X-User-Id`）
- 响应：`Content-Type: text/event-stream`

事件序列：

```
event: step
data: {"type":"DECISION","detail":{"intent":"RAG","reason":"..."},"ts":1728900000000}

event: step
data: {"type":"SUB_AGENT","detail":{"subAgent":"RAG","summary":"..."},"ts":1728900001000}

event: delta
data: {"text":"员工通过 OA 系统"}

event: delta
data: {"text":"提交请假申请……"}

event: done
data: {"reply":"员工通过 OA 系统提交请假申请……","tokens":{"prompt":980,"completion":28,"total":1008},"latencyMs":13472,"traceId":"7f3c2a1b9e4d4a6f","sessionId":3}

data: [DONE]
```

`step` 的 `detail` 示例：

- `DECISION`：`{"intent":"RAG","reason":"..."}`（intent ∈ `RAG/WEATHER/CHITCHAT/HIGH_RISK`）
- `TOOL_CALL`：`{"tool":"weather_forecast","input":{"city":"乌鲁木齐"},"outputSummary":"..."}`
- `TOOL_RESULT`：`{"tool":"weather_forecast","outputSummary":"乌鲁木齐今日晴，当前23.5℃…"}`
- `SUB_AGENT`：`{"subAgent":"RAG","summary":"..."}`
- `ANSWER`：`{"mode":"agent"}`（或 `"mode":"direct"` 无权限直答）

> 拉取建议：`curl.exe -N "http://localhost:18180/api/chat/stream?sessionId=3&message=今天乌鲁木齐天气怎么样" -H "X-Auth-Token: <token>"`。

---

## 6. 人工审批 `/api/approvals`（P1 变更）

### GET `/api/approvals/pending`

列出当前认证用户的 PENDING 审批单。

- ~~Query：`userId`~~（P1 已移除：现为裸 `GET /api/approvals/pending`，申请人从头解析）
- 请求头：`X-Auth-Token: <token>`
- 响应 `data`（`ApprovalDTO[]`）：

```json
[
  {
    "approvalId": 7,
    "action": "delete_doc",
    "params": "{\"docId\":5}",
    "target": "doc#5",
    "reason": "把 5 号文档删掉",
    "status": "PENDING",
    "requesterId": "alice",
    "createdAt": "2026-10-14T21:00:00"
  }
]
```

> `params` 为 JSON 文本（字符串）；`status` ∈ `PENDING / APPROVED / REJECTED`。

### GET `/api/approvals/{approvalId}`（P2 项4 新增：轮询异步执行结果）

查询审批详情，重点是审批通过后高危工具的**异步执行进度**。approve 受理后立即返回 `QUEUED`，前端轮询本接口直到 `executionState` 变为 `SUCCEEDED`（读 `finalAnswer`）或 `FAILED`（读 `errorMessage`/`errorCode`）。

- Path：`approvalId`
- 请求头：`X-Auth-Token: <token>`
- 响应 `data`（`ApprovalDetailDTO`）：

```json
{
  "approvalId": 9,
  "taskId": "94d0ab682cf94bfea625aa23aed632da",
  "action": "delete_doc",
  "params": "{\"docId\":14}",
  "target": "doc#14",
  "reason": "请帮我删除文档 docId=14",
  "status": "APPROVED",
  "executionState": "SUCCEEDED",
  "finalAnswer": "高危操作已执行完成：doc#14。文档 docId=14 已彻底删除（…）。",
  "errorMessage": null,
  "errorCode": null,
  "requesterId": "alice",
  "approverId": "admin",
  "createdAt": "2026-10-15T17:20:00",
  "resolvedAt": "2026-10-15T17:20:01"
}
```

> `executionState` 流转：`QUEUED`（已受理排队）→ `RUNNING`（执行中）→ `SUCCEEDED` / `FAILED`。
> 上下文丢失（P2 项7）时：`executionState=FAILED`、`errorCode=APPROVAL_CONTEXT_LOST`、`errorMessage=任务上下文已过期，请重新发起任务`，且**不会**执行删除。

### POST `/api/approvals/{approvalId}/approve`

批准并恢复挂起任务（P2 项4：**仅置位 + 异步执行**，不再在 HTTP 线程同步跑高危工具）。

- Path：`approvalId`
- 请求体（`ApproveRequest`，**整个 body 可选**）：

```json
{ "note": "确认删除" }
```

> ~~`userId`~~ 字段 @Deprecated 忽略——审批人取当前认证用户；`note` 预留不参与逻辑。
> **P1 项3**：重复/并发审批返回 `code=3003`（`APPROVAL_STATE_CHANGED`）。

- 响应 `data`（`ApprovalResult`，受理即返回，**最终结果请轮询 `GET /api/approvals/{id}`**）：

```json
{
  "status": "APPROVED",
  "executionState": "QUEUED",
  "finalAnswer": null,
  "errorCode": null,
  "errorMessage": null,
  "agentSteps": [],
  "tokens": { "prompt": 0, "completion": 0, "total": 0 },
  "latencyMs": 44,
  "taskId": "94d0ab682cf94bfea625aa23aed632da"
}
```

> P2 项4 起：`finalAnswer/agentSteps` 不再由 approve 同步返回——高危工具在独立线程池异步执行，
> 执行结果写入审批单后经 `GET /api/approvals/{id}` 轮询读取。`latencyMs` 是受理耗时（毫秒级），非工具耗时。
> 重复审批已处理的单子返回 **`code=3003`**（P1 项3 起；此前为 1001）。

### POST `/api/approvals/{approvalId}/reject`

拒绝，任务置 FAILED。

- Path：`approvalId`
- 请求体（`RejectRequest`，`reason` 必填）：

```json
{ "reason": "该文档仍在被引用，暂不删除" }
```

> ~~`userId`~~ 字段 @Deprecated 忽略——审批人取当前认证用户；重复/并发同样返回 `code=3003`。

- 响应 `data`（`ApprovalResult`）：

```json
{
  "status": "REJECTED",
  "finalAnswer": "该操作已被拒绝（理由：该文档仍在被引用，暂不删除）",
  "agentSteps": [],
  "tokens": { "prompt": 0, "completion": 0, "total": 0 },
  "latencyMs": 0,
  "taskId": "7f3c2a1b9e4d4a6f"
}
```

---

## 7. 可观测 `/api/badcases`、`/api/observability/metrics`

### GET `/api/badcases`

最近坏例列表。

- Query：`limit`（默认 20）
- 响应 `data`（`BadCaseDTO[]`）：

```json
[
  {
    "badCaseId": 2,
    "question": "某个库里没有的问题",
    "type": "ZERO_HIT",
    "detail": "授权库零命中",
    "createdAt": "2026-10-14T21:05:00"
  }
]
```

> `type` 取值 `ZERO_HIT / TOOL_ERROR / LLM_ERROR / OVERSCOPE`。

### GET `/api/observability/metrics`

聚合指标快照（JVM 内存聚合，重启清零）。

- 请求头：无
- 响应 `data`（`MetricsSnapshot`）：

```json
{
  "totalRequests": 12,
  "avgLatencyMs": 8421.5,
  "totalPromptTokens": 10240,
  "totalCompletionTokens": 312,
  "toolCallCount": 9,
  "badCaseCount": 1
}
```

---

## 8. 评测 `/api/eval`

### POST `/api/eval/run`

跑离线评测集（演示固定 `demo`，实跑 LLM/检索，耗时较长）。

- 请求头：`Content-Type: application/json`
- 请求体（`EvalRunRequest`，整个 body 可选，缺省 `testSet="demo"`）：

```json
{ "testSet": "demo" }
```

- 响应 `data`（`EvalResult`）：

```json
{
  "metrics": {
    "recallAtK": 1.0,
    "precisionAtK": 0.667,
    "mrr": 0.9,
    "hallucinationRate": 0.0
  },
  "cases": [
    { "question": "请假的流程是什么？", "hit": true, "reason": "命中期望docId=[3], 实际命中=[3,1,4]" }
  ]
}
```

> `metrics` 字段逐字对齐 `RagMetrics`：`recallAtK / precisionAtK / mrr / hallucinationRate`（均为 double，保留 3 位小数）；`cases[]` 元素 `{question, hit, reason}`。
