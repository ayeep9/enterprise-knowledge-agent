# 工作状态快照 —— main 基线锁定 + feature/distributed-agent 分支已创建 ✅

> 更新时间：2026-10-16（MQ 落地闭环 + 分布式分支创建完成）
> 状态：**main 单体基线全功能闭环并锁定；feature/distributed-agent 分布式演进分支已从 main@35e4a5a 切出并推送 Gitee；分布式迭代起点就绪（待口令逐阶段触发）**。

---

## 一、当前基线总览

- **main 分支**（单机稳定基线，已锁定）：HEAD `35e4a5a`（远端同步）；144 单元测试全绿；E2E 10/10 PASS；5 容器 healthy；MQ 容器落地+真实联调完成；后端运行中（PID 28544，18080 UP）。
- **feature/distributed-agent 分支**：本地 + 远端 Gitee 均存在，快照源自 main@35e4a5a；HEAD `9b9c80d`（远端 9b9c80dc19a0b3ba70d5db5e329bbd60d4ad81c1）。
- 分支隔离铁律：**feature 代码严禁合并回 main；main 不做任何分布式改造；分布式开发只允许在 feature 分支执行；禁止跨分支交叉提交。**

## 二、MQ 落地（已闭环，2026-10-16）

- 镜像 `rabbitmq:3.13-management`（392MB）网络恢复后拉取成功；rag-rabbitmq 容器 healthy（AMQP 15672→5672、Management 25672→15672、ragmq/ragmq2026、卷 rag-rabbitmq-data、复用 rag-agent-net）。
- 真实联调全项通过：MQ 连接、消费端执行、**持久化（杀 JVM 后消息仍在并自动捞起）**、幂等（同 approvalId 重复消息跳过）、DLQ（复核发现并修复毒消息静默丢弃缺陷 → x-death 进 DLQ + 完整日志留痕）、回滚（切回 async 零 MQ 连接）。
- 默认配置保持 `rag.approval.executor=async`（单机演示零 MQ 依赖承诺）；mq 模式启用步骤见 docs/prod-p4c.md。
- Git：`fef2ee2 feat: MQ 容器落地` + `35e4a5a fix: 补齐 DLQ 路由接线` 已推送 Gitee main。

## 三、P5 ModelGateway 网关通用化（已闭环）

- OpenAI 兼容网关：`OpenAiCompatModelGateway` + `OpenAiCompatEmbeddingClient`（消除 OllamaEmbeddingClient 硬编码）；api-key `${RAG_LLM_API_KEY:}` 环境变量注入；统一异常映射（5003 EMBEDDING_UNAVAILABLE / 5004 LLM_UNAVAILABLE——与任务书编号差异已记录，语义一致）；默认 Ollama qwen3-4b/bge-m3。
- 143→144 测试演进；Gitee 提交 `8b860c9`（P5）+ `1b61d5b`/`30de9ab`（存档补记）。

## 四、feature/distributed-agent 分支初始化（本次完成）

- 创建时间：2026-10-16；基线：main@35e4a5a（工作区干净校验通过）。
- 文档骨架（零业务代码改动，commit 9b9c80d）：
  - `docs/distributed-design-contract.md`：分布式架构契约（铁律 R1-R5、三模块目标架构 gateway/agent/rag-service、端口规划、Nacos/Redis锁/Seata/Sentinel/链路追踪选型、数据层策略、ADR 占位）。
  - `docs/distributed-roadmap.md`：P1 模块拆分 → P2 Nacos 配置中心 → P3 分布式锁 → P4 分布式事务 → P5 限流熔断 → P6 链路追踪（各阶段目标/范围/门禁）。
- 推送：`git push -u origin feature/distributed-agent` 成功；远端 hash `9b9c80dc19a0b3ba70d5db5e329bbd60d4ad81c1`。
- main 回归验证（切回后实测）：`mvn clean package` 144 全绿 BUILD SUCCESS；e2e-demo.ps1 10/10 PASS；后端重启运行中（PID 28544）；容器 5 healthy。

## 五、待命口令（下一步可触发）

1. **`分布式P1 模块拆分`**：feature 分支拆 agent-service / rag-service / gateway-service（三模块 Maven，公共代码抽 rag-common，HTTP 通信，静态地址单机可跑）。
2. **`分布式P2 配置中心接入`**：Nacos 接入（优先 Docker 容器；D:\Nacos\nacos 兜底；端口 18848/18849 实测避让）。
3. **`落地 MQ`**（已完成，不再需要）；main 分支不再新增单体功能（仅 bug 修复与文档微调）。

## 六、恢复接续步骤（下次会话照做）

1. 读本文件恢复上下文。
2. main 基线核对：`git status -sb`（应干净）、`git log --oneline -1`（应 35e4a5a）、后端 18080 健康、`docker compose ps` 5 容器 healthy。
3. 分布式任务：切到 feature/distributed-agent 分支再开发（严禁在 main 做分布式改造）。
4. 执行 Agent `o_000EMjKVCtT` 可唤醒待命（如任务规模需要）；简单 Git/文档操作 MainAgent 直接执行。
5. 用户新指令正常处理；遇需用户决策的分叉先报告。

## 七、关键档案

- Gitee：https://gitee.com/ayeep/enterprise-knowledge-agent.git（main + feature/distributed-agent）
- 本地中间件兜底：Redis(D:\redis)、Nacos(D:\Nacos\nacos)、Seata(D:\Seata\seata-server-1.7.1\seata)、Sentinel(D:\Sentinel)——**仅 feature 分支评估使用**。
- 历史诚实披露：多轮工具桥接挂起均已按止损协议闭环；e2e 天气项曾因 open-meteo 瞬时不可达 FAIL 一次（重跑 10/10 恢复）；mvn clean 曾因运行中后端锁 jar 失败（停后端重建后恢复）。
