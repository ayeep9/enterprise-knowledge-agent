package com.rag.gateway.chat;

import com.rag.agent.service.agent.MainAgent;

import java.util.Set;

/**
 * ============================================================================
 * P4-1 gateway 主代理调用端口（agent.call-mode 切换点）
 * ----------------------------------------------------------------------------
 * local    ：进程内直接调 MainAgent（聚合部署，无 RPC）。
 * openfeign：经 Nacos 发现 rag-agent，调 /internal/agent/chat 远程编排（独立进程 18081）。
 * ChatService 只认本端口，业务语义零变更。
 */
public interface AgentChatPort {

    /**
     * 跑一轮主代理编排。
     *
     * @param traceId      链路 ID
     * @param sessionId    会话 ID
     * @param userId       用户 ID
     * @param message      用户问题
     * @param visibleDocIds 可见 doc_id 集合
     * @return 编排结果
     */
    MainAgent.MainAgentResult run(String traceId, Long sessionId, String userId,
                                  String message, Set<Long> visibleDocIds);
}
