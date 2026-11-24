package com.rag.agent.engine;

import com.rag.agent.service.agent.MainAgent;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.function.Consumer;

/**
 * ============================================================================
 * 自研状态机引擎适配 SelfBuiltReActAgentEngine（P26：可选/回退引擎）
 * ----------------------------------------------------------------------------
 * 只是把存量 {@link MainAgent} 包成统一 AgentEngine 接口，不改其任何逻辑：
 *   - 意图路由、子代理隔离、HITL 挂起、坏例登记、状态机全部保持 P3/P5 行为；
 *   - P7–P25 历史门禁在该模式下应零回归（门禁②）。
 */
@Component
public class SelfBuiltReActAgentEngine implements AgentEngine {

    /** 引擎标识（metrics 标签值） */
    public static final String ENGINE = AgentEngineSettings.MODE_SELF_BUILT;

    private final MainAgent mainAgent;

    public SelfBuiltReActAgentEngine(MainAgent mainAgent) {
        this.mainAgent = mainAgent;
    }

    @Override
    public String name() {
        return ENGINE;
    }

    @Override
    public boolean available() {
        return mainAgent != null;
    }

    @Override
    public MainAgent.MainAgentResult run(String traceId, Long sessionId, String userId,
                                         String query, Set<Long> visibleDocIds) {
        return mainAgent.run(traceId, sessionId, userId, query, visibleDocIds);
    }

    @Override
    public MainAgent.MainAgentResult run(String traceId, Long sessionId, String userId,
                                         String query, Set<Long> visibleDocIds,
                                         Consumer<String> onToken) {
        return mainAgent.run(traceId, sessionId, userId, query, visibleDocIds, onToken);
    }
}
