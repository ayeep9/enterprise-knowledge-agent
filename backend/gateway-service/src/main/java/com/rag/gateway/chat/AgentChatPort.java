package com.rag.gateway.chat;

import com.rag.agent.service.agent.MainAgent;

import java.util.Set;
import java.util.function.Consumer;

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

    /**
     * P5-C：流式编排（onToken 逐 token 回调）。
     * 默认退化为同步 run()（openfeign 远程端口不经此路径，remote 走 WebClient）；
     * LocalAgentChatPort 覆盖为进程内 MainAgent.run(...,onToken) 逐 token。
     */
    default MainAgent.MainAgentResult runStream(String traceId, Long sessionId, String userId,
                                                String message, Set<Long> visibleDocIds,
                                                Consumer<String> onToken) {
        return run(traceId, sessionId, userId, message, visibleDocIds);
    }
}
