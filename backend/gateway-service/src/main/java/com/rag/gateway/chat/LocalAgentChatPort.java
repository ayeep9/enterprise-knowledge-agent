package com.rag.gateway.chat;

import com.rag.agent.service.agent.MainAgent;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Set;
import java.util.function.Consumer;

/** local 模式：进程内直调 MainAgent（聚合部署默认）。 */
@Component
@ConditionalOnProperty(name = "agent.call-mode", havingValue = "local", matchIfMissing = true)
public class LocalAgentChatPort implements AgentChatPort {

    private final MainAgent mainAgent;

    public LocalAgentChatPort(MainAgent mainAgent) {
        this.mainAgent = mainAgent;
    }

    @Override
    public MainAgent.MainAgentResult run(String traceId, Long sessionId, String userId,
                                         String message, Set<Long> visibleDocIds) {
        return mainAgent.run(traceId, sessionId, userId, message, visibleDocIds);
    }

    @Override
    public MainAgent.MainAgentResult runStream(String traceId, Long sessionId, String userId,
                                               String message, Set<Long> visibleDocIds,
                                               Consumer<String> onToken) {
        return mainAgent.run(traceId, sessionId, userId, message, visibleDocIds, onToken);
    }
}
