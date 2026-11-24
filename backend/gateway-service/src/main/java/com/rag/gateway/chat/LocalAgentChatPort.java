package com.rag.gateway.chat;

import com.rag.agent.engine.AgentFacade;
import com.rag.agent.service.agent.MainAgent;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Set;
import java.util.function.Consumer;

/**
 * local 模式：进程内直调 {@link AgentFacade}（聚合部署默认）。
 * ------------------------------------------------------------
 * P26：入口从 MainAgent 改为 AgentFacade —— 由门面按 rag.agent.engine-mode 路由
 *   spring-ai-alibaba（默认）/ self-built（自研状态机），接口与返回结构完全不变，
 *   因此 ChatService 与前端零改动。
 */
@Component
@ConditionalOnProperty(name = "agent.call-mode", havingValue = "local", matchIfMissing = true)
public class LocalAgentChatPort implements AgentChatPort {

    private final AgentFacade agentFacade;

    public LocalAgentChatPort(AgentFacade agentFacade) {
        this.agentFacade = agentFacade;
    }

    @Override
    public MainAgent.MainAgentResult run(String traceId, Long sessionId, String userId,
                                         String message, Set<Long> visibleDocIds) {
        return agentFacade.run(traceId, sessionId, userId, message, visibleDocIds);
    }

    @Override
    public MainAgent.MainAgentResult runStream(String traceId, Long sessionId, String userId,
                                               String message, Set<Long> visibleDocIds,
                                               Consumer<String> onToken) {
        return agentFacade.run(traceId, sessionId, userId, message, visibleDocIds, onToken);
    }
}
