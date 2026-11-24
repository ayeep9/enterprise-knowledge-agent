package com.rag.agent.engine;

import com.rag.agent.service.agent.MainAgent;

import java.util.Set;
import java.util.function.Consumer;

/**
 * ============================================================================
 * Agent 引擎统一接口 AgentEngine（P26 双编排引擎门面）
 * ----------------------------------------------------------------------------
 * 两套实现：
 *   - {@code SpringAiAlibabaAgentEngine}：默认主线，基于 Spring AI Alibaba ReactAgent；
 *   - {@code SelfBuiltReActAgentEngine}：存量自研状态机（MainAgent），保留为可选/回退引擎。
 *
 * 约束：
 *   1. 入参、返回统一为 {@link MainAgent.MainAgentResult}，上层（AgentFacade → ChatService）
 *      无感知；approvalId 语义与自研链路完全一致；
 *   2. onToken 非空表示流式（SSE delta），null 表示同步；
 *   3. 引擎实现不得改变业务表结构，快照存 rag_agent_snapshot（V14）。
 */
public interface AgentEngine {

    /**
     * 引擎标识（同时作为 metrics 标签 agent_engine 的取值）。
     *
     * @return spring-ai-alibaba / self-built
     */
    String name();

    /**
     * 引擎当前是否可用（依赖就绪 + 开关打开）。
     *
     * @return true=可路由
     */
    boolean available();

    /**
     * 同步执行一轮编排。
     *
     * @param traceId       链路/任务 ID
     * @param sessionId     会话 ID
     * @param userId        用户 ID
     * @param query         用户问题
     * @param visibleDocIds 用户可见 doc_id
     * @return 编排结果
     */
    MainAgent.MainAgentResult run(String traceId, Long sessionId, String userId,
                                  String query, Set<Long> visibleDocIds);

    /**
     * 流式执行一轮编排（默认退化为同步）。
     *
     * @param onToken 逐 token 回调
     * @return 编排结果
     */
    default MainAgent.MainAgentResult run(String traceId, Long sessionId, String userId,
                                          String query, Set<Long> visibleDocIds,
                                          Consumer<String> onToken) {
        return run(traceId, sessionId, userId, query, visibleDocIds);
    }
}
