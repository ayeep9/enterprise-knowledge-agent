package com.rag.gateway.chat;

import com.rag.agent.service.agent.MainAgent;
import com.rag.gateway.feign.AgentFeignClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * openfeign 模式：gateway → rag-agent(18081) /internal/agent/chat 远程主代理编排。
 * 远程返回的 MainAgentResult 与本地 record 同构（Jackson 经 -parameters 还原）。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "agent.call-mode", havingValue = "openfeign")
public class RemoteAgentChatPort implements AgentChatPort {

    private final AgentFeignClient feign;

    public RemoteAgentChatPort(AgentFeignClient feign) {
        this.feign = feign;
    }

    @Override
    public MainAgent.MainAgentResult run(String traceId, Long sessionId, String userId,
                                         String message, Set<Long> visibleDocIds) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("traceId", traceId);
        body.put("sessionId", sessionId);
        body.put("userId", userId);
        body.put("message", message);
        body.put("visibleDocIds", new ArrayList<>(visibleDocIds));
        log.info("[RemoteAgentChatPort] gateway→rag-agent /internal/agent/chat traceId={}", traceId);
        return feign.chat(body);
    }
}
