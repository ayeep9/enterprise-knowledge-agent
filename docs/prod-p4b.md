# 生产化 P4b：阶段 B 认证增强（R2 观察建议 #2，2026-10-16）

> 依据：`docs/review-report-r2.md` 第四节「观察建议 #2：演示密码忽略、token 无设备绑定」。
> 本期只落地三项：**B1 BCrypt 密码哈希 / B2 token 设备·IP 绑定 / B3 登出黑名单评估 + 滑动续期**。
> 明确不做（超出本期范围）：OAuth2/JWT Resource Server、完整 Spring Security 过滤链、登录限流/验证码。

---

## 一、三项设计说明

### B1：BCrypt 密码哈希

- **依赖**：仅引入 `org.springframework.security:spring-security-crypto`（**版本 6.5.1**，由 Spring Boot 3.5.3 BOM 托管，`mvn dependency:list` 实测确认 `spring-security-crypto:jar:6.5.1:compile`）。它只含 `PasswordEncoder/BCryptPasswordEncoder` 等哈希工具类，**不引入** spring-security-config/web 的完整过滤链，因此既有自研 `UserContextFilter` 认证流程零改动（自动装配不会锁死全部端点）。
- **存储**：Flyway `V4__users_password_hash.sql` 给 `users` 表加 `password_hash VARCHAR(60) NULL`（BCrypt 输出固定 60 字符 `$2a$10$...`）。NULL = 未设置密码，登录返回 `PASSWORD_NOT_SET(1006)`「请先设置密码」。
- **种子 backfill**：`DataSeeder` 启动幂等——alice/bob 若 `password_hash` 为空，用演示默认密码 **`rag123456`**（`rag.auth.seed-demo-password`）生成 BCrypt 哈希补齐；**已有哈希的用户不覆盖**（避免每次启动重置用户改过的密码）。
- **登录改造**：`POST /api/auth/login` 的 `password` 改为**必填**（缺失 → `BAD_REQUEST(1001)`）；BCrypt.matches 校验；**错误码不泄露账号存在性**——「用户不存在」与「密码错误」同返 `AUTH_FAILED(1007)「用户名或密码错误」`，且用户不存在时仍做一次 dummy BCrypt.matches 抹平计时侧信道。
- **改密端点（可选演示）**：`POST /api/auth/change-password` `{oldPassword,newPassword}`（需 token，新密码≥8 位）。改密成功后「改密纪元」+1，该用户所有已发 token 下次 resolve 即失效（全端下线）。

> 演示/生产差异：演示默认密码 rag123456 仅写在 README/配置；生产应走首登强制改密 + 登录限流 + 图形验证码，BCrypt cost 可按 CPU 上调到 12。

### B2：token 设备 / IP 绑定

- **Redis value 由纯 userId 改为结构化 JSON**（新 record `TokenSession`）：
  `{userId, deviceFingerprint, loginIp, issuedAt, ttlSeconds, pwdEpoch}`。
- **采集**：login 时读请求头 `X-Device-Fingerprint`（可选）与客户端 IP（`X-Forwarded-For` 首跳优先，否则 `remoteAddr`；注释标明代理部署注意——直连公网时 XFF 可伪造，生产应由受信网关覆盖该头）。
- **resolve 校验强度（刻意不对称）**：
  - **设备指纹 = 强绑定**：签发时绑定了指纹的 token，请求指纹不一致 → 直接拒绝 `TOKEN_DEVICE_MISMATCH(1008)`。签发时未带指纹则不校验（Postman/脚本友好）。
  - **IP = 弱绑定**：IP 漂移**默认仅 warn 日志、仍放行**（`rag.auth.ip-strict=false`）；固定办公网/VPN 场景把 `rag.auth.ip-strict=true` 打开才升级为拒绝（同 1008）。
  - **选择理由**：NAT/移动网络下大量用户共享出口 IP、家庭宽带出口 IP 日常漂移，IP 强绑误杀率高；而设备指纹由客户端主动持有、伪造者拿不到原指纹，做强绑定收益/代价比更高。

### B3：登出黑名单评估 + 滑动续期

- **保留 logout = 删 Redis key 语义**。
- **黑名单评估结论：当前方案无需 token 黑名单**。理由：
  1. token 是**服务端随机串存 Redis**（不是无状态 JWT），logout 即删 key，天然即时失效，不依赖过期时间；
  2. 改密通过「改密纪元 `auth:epoch:{userId}` +1」让旧 token 即刻失效，等价于「该用户全端登出」；
  3. 因此登出/改密都已是服务端即时动作，再维护一份黑名单（redis set）纯属冗余。
  - **未来何时才需要黑名单**：一旦换成 **JWT 无状态方案**（签名自包含、服务端不存会话），logout 无法让 JWT 在到期前失效，那时才必须引入 Redis 黑名单（jti 短期缓存）。
- **滑动续期**：resolve 成功时若剩余 TTL < `rag.auth.sliding-renewal-threshold-seconds`（默认 6h=21600s）且开关 `rag.auth.sliding-renewal-enabled=true`，把该 token TTL 续回满额 24h——活跃会话不过期。

---

## 二、改动文件清单

**后端源码（main）**
| 文件 | 改动 |
|---|---|
| `backend/pom.xml` | +`spring-security-crypto`（BOM 托管 6.5.1，注释说明不引完整过滤链） |
| `.../config/AuthProperties.java` | +`seedDemoPassword/ipStrict/slidingRenewalEnabled/slidingRenewalThresholdSeconds/tokenEpochKeyPrefix` |
| `.../config/AuthBeans.java` | 新增：`@Bean PasswordEncoder = new BCryptPasswordEncoder()` |
| `.../config/DataSeeder.java` | 注入 encoder/props，幂等 backfill 种子用户 BCrypt 哈希 |
| `.../entity/UserEntity.java` | +`passwordHash`（映射 `password_hash` VARCHAR(60)） |
| `.../service/auth/AuthService.java` | 重写：BCrypt 登录、结构化 TokenSession、设备/IP 校验、滑动续期、改密纪元、`changePassword`、`clientIp` 静态解析 |
| `.../service/auth/TokenSession.java` | 新增 record（Redis token 值结构） |
| `.../controller/AuthController.java` | login 带指纹头/IP；新增 `POST /change-password`；me 透传指纹/IP |
| `.../context/UserContextFilter.java` | resolve 时传入 `X-Device-Fingerprint` 与 `clientIp` |
| `.../dto/request/LoginRequest.java` / `ChangePasswordRequest.java` | password 必填注释 / 新增改密请求 DTO |
| `.../common/ErrorCode.java` | +1006 PASSWORD_NOT_SET / 1007 AUTH_FAILED / 1008 TOKEN_DEVICE_MISMATCH |
| `backend/src/main/resources/db/migration/V4__users_password_hash.sql` | 新增：`ALTER TABLE users ADD password_hash VARCHAR(60)` |
| `backend/src/main/resources/application.yml` | +`rag.auth.seed-demo-password / ip-strict / sliding-renewal-* / token-epoch-key-prefix` |

**测试（test）**
| 文件 | 改动 |
|---|---|
| `.../service/auth/AuthServiceTest.java` | 重写：18 用例（BCrypt 必填/错误码不泄露/设备绑定/IP 严格与否/改密纪元/滑动续期） |
| `.../db/FlywayMigrationTest.java` | +V4 断言（`ALTER TABLE users` / `password_hash` / `VARCHAR(60)`） |

**文档 / 脚本**
- `docs/api.md`（§0.2 鉴权、§0.3 错误码 +1006/1007/1008、§1 认证接口含 change-password）
- `README.md`（依赖表 +spring-security-crypto 6.5.1、配置项表、凭据表种子密码 rag123456、认证功能描述）
- `postman/rag-agent.postman_collection.json`（login body 带 password、+X-Device-Fingerprint 头、新增 change-password 请求）
- `scripts/e2e-demo.ps1`（新增「密码登录 alice/rag123456」步骤，后续请求改带 `X-Auth-Token` + 同一设备指纹）
- `docs/prod-p4b.md`（本文）

---

## 三、新增/变更接口与错误码

| 接口 | 变更 |
|---|---|
| `POST /api/auth/login` | `password` **必填**（缺→1001）；支持可选头 `X-Device-Fingerprint`；错密码/用户不存在同返 1007；未设密码 1006；Redis 值改结构化 JSON |
| `POST /api/auth/change-password` | **新增**，`{oldPassword,newPassword}`，需 token+同指纹；改密后旧 token 全失效 |
| `POST /api/auth/logout` | 语义不变（删 Redis key） |
| `GET /api/auth/me` | 透传指纹/IP，参与设备校验 |

| code | 常量 | 含义 |
|---|---|---|
| 1006 | PASSWORD_NOT_SET | 用户存在但未设置密码 |
| 1007 | AUTH_FAILED | 用户名或密码错误（不泄露账号是否存在） |
| 1008 | TOKEN_DEVICE_MISMATCH | 设备指纹不一致 / ip-strict 下 IP 变化 |

---

## 四、构建结果

- 命令：`cd backend; mvn clean package`（日志 `logs/build-p4b.log`）。
- **Tests run: 127, Failures: 0, Errors: 0, Skipped: 0 → BUILD SUCCESS**。
- 测试演进：114（R2 前）→ **127**（AuthServiceTest 6→18，FlywayMigrationTest +1，其余 109 项语义无回归）。
- jar：`backend/target/rag-agent-backend-1.0.0.jar`，168,236,672 字节，构建时间 2026-10-16 14:39:53。

---

## 五、运行时验证记录（实测输出）

> 后端以默认配置运行，PID **26532**，日志 `logs/prod-p4b-backend.log`。

**1. Flyway 升级 + 种子 backfill（启动日志）**
```
o.f.core.internal.command.DbMigrate : Current version of schema `rag_agent`: 3
o.f.core.internal.command.DbMigrate : Migrating schema `rag_agent` to version "4 - users password hash"
o.f.core.internal.command.DbMigrate : Successfully applied 1 migration ... now at version v4
c.rag.agent.config.DataSeeder      : 种子用户 alice 已 backfill 演示密码 BCrypt 哈希（...rag123456）
c.rag.agent.config.DataSeeder      : 种子用户 bob 已 backfill 演示密码 BCrypt 哈希（...rag123456）
```

**2. 登录与错误码**
```
# 正确密码
POST /api/auth/login {"userId":"alice","password":"rag123456"} +X-Device-Fingerprint: fp-live-1
→ code=0, token=bf81acf808572410e34c2bc969e1050fd7930ae6aa376114e014df1f0f3a8e29

# 错误密码
POST /api/auth/login {"userId":"alice","password":"badpass"}
→ http=200 code=1007 msg=用户名或密码错误

# 缺 password
POST /api/auth/login {"userId":"alice"}
→ http=200 code=1001 msg=请求参数不合法: password 不能为空

# 不存在用户（与错密码同码，不泄露）
POST /api/auth/login {"userId":"nobody","password":"x"}
→ http=200 code=1007 msg=用户名或密码错误
```

**3. 设备 / IP 绑定（token=bf81…）**
```
# 同指纹访问 /me
GET /api/auth/me  X-Auth-Token: bf81…  X-Device-Fingerprint: fp-live-1
→ http=200 code=0 user=alice

# 换指纹访问（拒绝）
GET /api/auth/me  X-Auth-Token: bf81…  X-Device-Fingerprint: fp-EVIL-999
→ http=401 code=1008 msg=登录环境与签发时不一致…: device fingerprint mismatch

# 同指纹 + 伪造 XFF=1.2.3.4（默认仅告警仍放行）
GET /api/auth/me  X-Auth-Token: bf81…  X-Device-Fingerprint: fp-live-1  X-Forwarded-For: 1.2.3.4
→ http=200 code=0 user=alice   （日志：IP 漂移仅告警，ip-strict=false）
```

**4. logout 即时失效**
```
POST /api/auth/logout  X-Auth-Token: <新token> → {"loggedOut":true}
GET  /api/auth/me      X-Auth-Token: <同token>
→ http=401 code=1005 认证令牌已过期或不存在
```

**5. 滑动续期**：剩余 TTL < 6h 才续满，路径由单测覆盖（`resolve_ttlBelowThreshold_slidingRenewsToFull`：剩余 100s → `redis.expire(key, 86400s)`；`ttlAboveThreshold_noRenewal`、`slidingDisabled_noRenewal` 反证）。新登录 TTL=86400s > 阈值，运行时不触发续期属正确行为。

**6. 全量回归 `scripts/e2e-demo.ps1`：PASS=10 FAIL=0**
```
[PASS] 健康检查           status=UP mysql/redis/milvus/minio/ollama 全 UP
[PASS] 密码登录(alice)     userId=alice
[PASS] 创建会话 / 上传员工手册 / 知识库问答(请假流程,SUB_AGENT命中) / 天气问答(乌鲁木齐+℃)
[PASS] 上传一次性文档 → 高危删除聊天(审批编号16) → approve → execState=SUCCEEDED
[PASS] 软删除语义(/docs无且/recycle有)
```

---

## 六、遗留与后续

- 滑动续期的「Redis TTL 实测变化」未在线上截取（需剩余 TTL<6h 才触发，新登录 token 不满足）；逻辑由 3 个单测锁定。
- `ip-strict=true` 严格拒绝分支未在线上切换验证（改配置重启即可），单测 `resolve_ipChange_strictMode_rejected` 覆盖。
- 生产化下一步（非本期）：JWT/OAuth2 Resource Server（届时再引入黑名单）、登录限流/验证码、BCrypt cost 上调。
