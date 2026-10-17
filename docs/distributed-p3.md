# 分布式 P3：Redis 分布式锁 + Agent 任务并发争抢互斥

分支：feature/distributed-agent（基线 0a5819e，P2 完成）
日期：2026-10-17

## 1. 锁选型与版本依据

选 **redis-simple（SETNX + PX + Lua 持有者校验）**，复用已有 Spring Data Redis（StringRedisTemplate），零新依赖，单实例开箱一致。

| 候选 | 结论 |
|---|---|
| redis-simple（演示默认） | 采用。`SET key owner NX PX ttl` 原子加锁；Lua `GET==owner 才 DEL` 解锁 |
| Redisson（生产推荐） | 待接入：watchdog 自动续期、可重入、集群哨兵。Redisson 官方最新稳定版 3.x（兼容 Spring Boot 3.5.3/Java17，坐标 `org.redisson:redisson-spring-boot-starter`）。本期未引入——单机演示规模下 SETNX 足够，且无 watchdog 续期需求（TTL 设够即可）。配置 `rag.lock.impl=redisson` 预留切换位 |

与 Redisson 的差异已在 `RedisSimpleLockService` 类注释写明：无 watchdog（TTL 必须覆盖最长任务时间）、不可重入。

## 2. key / TTL / 持有者规范

- key：`rag:lock:{业务域}:{目标}`，例：
  - `rag:lock:outbox:rescan`（补偿重扫）
  - `rag:lock:recycle:purge`（过期清理）
  - `rag:lock:approval:{approvalId}`（审批高危执行）
- TTL：必须覆盖任务最长执行时间，超时自动释放防死锁：
  - outbox rescan：2min；recycle purge：10min；approval 执行：5min。
- 持有者：owner=UUID，Lua 原子校验才删，防误删他人锁。
- 配置 `rag.lock.*`：impl=redis-simple（默认）/ enabled=true / defaultTtlSeconds=120。

## 3. 改造点清单（业务逻辑零变更，仅加锁包裹）

| 文件 | 改动 |
|---|---|
| common-core `lock/LockService.java`（新） | 锁抽象：tryLock/unlock/runWithLock/callWithLock |
| common-core `lock/RedisSimpleLockService.java`（新） | redis-simple 实现，Redis 不可达降级为拿不到锁 |
| common-core `config/LockProperties.java`（新） | rag.lock.* 属性类 |
| rag `doc/OutboxCompensationScheduler.java` | rescan() 外套 `rag:lock:outbox:rescan`（原 doRescan 逻辑不动） |
| rag `doc/RecyclePurgeScheduler.java` | autoPurgeExpired() 外套 `rag:lock:recycle:purge` |
| agent `service/agent/ApprovalExecutionService.java` | execute() 外套 `rag:lock:approval:{id}`，锁获取失败=已有实例执行，绝不重复高危执行；锁内仍是原幂等复核 |

纪律：
- 调度类锁获取失败 → 跳过本轮（下轮再来），不重复补偿；
- 审批类锁获取失败 → 直接 return（approval_id 幂等 + 分布式锁双保险，副作用不重试）；
- Redis 不可达 → tryLock 捕获异常返回 null，调用方按上述降级，不放大为服务不可用。

## 4. 并发互斥实测证据（单机模拟双实例争抢）

redis-cli 直连 rag-redis 16379：
```
A: SET rag:lock:approval:9999 ownerA NX PX 60000  → OK
B: SET rag:lock:approval:9999 ownerB NX PX 60000  → (nil)   # 拿不到
Lua: GET==ownerA 才 DEL                             → 1        # 仅 A 能解锁
B: SET ... ownerB NX PX                            → OK       # A 释放后 B 拿到
```
等价性论证：单机 redis-cli 的 NX 语义与真双实例跨进程争抢完全一致（同一 Redis 实例是唯一裁决者）；JVM 内多线程争抢只是子集。

## 5. 门禁

- `mvn clean package` BUILD SUCCESS；**149 全绿**（common 19[+5 锁单测]/rag 64/agent 41/gateway 25），原 144 零回归。
- gateway 18080 health UP；e2e 10/10；MQ async 默认零 amqp；5 容器 healthy。

## 6. 已知局限 / 待办

- 无 watchdog 续期：长任务 TTL 须留余量；生产切 Redisson。
- 真双实例争抢未在本环境跑（单机 redis 语义等价已论证）。
- OpenFeign 跨进程、容器 Nacos 留待后续口令。
