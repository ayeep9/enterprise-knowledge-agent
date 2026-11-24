package com.rag.agent.engine;

import com.rag.agent.service.agent.AgentIntentPolicy;
import com.rag.agent.service.agent.MainAgent;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * ============================================================================
 * 高危工具拦截切面 AgentApprovalAspect（P26：HITL，不改框架源码）
 * ----------------------------------------------------------------------------
 * 设计：
 *   切在 SpringAI 主引擎的 run(...) 入口（而不是 ReactAgent 内部），
 *   命中删除类请求时直接挂起（落审批单 + 会话快照），根本不进入模型推理，
 *   因此不会出现「模型已经调用工具、审批单却后置」的竞态；
 *   框架升级（ReactAgent API 变化）只需调整引擎适配层，切面不动。
 *
 * 约束：
 *   - 仅 spring-ai-alibaba 模式生效（self-built 由 MainAgent 自身挂起，避免双挂起）；
 *   - 不绑定 pointcut 参数，改为从 pjp.getArgs() 读取，兼容 run(5 参) / run(6 参)
 *     两个重载（Spring AOP 对 args(..., ..) 绑定在 CGLIB 代理下会抛
 *     "Required to bind 6 arguments, but only bound 1"，故避开该写法）。
 */
@Slf4j
@Aspect
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class AgentApprovalAspect {

    private final HighRiskApprovalCoordinator coordinator;
    private final AgentEngineSettings settings;

    public AgentApprovalAspect(HighRiskApprovalCoordinator coordinator, AgentEngineSettings settings) {
        this.coordinator = coordinator;
        this.settings = settings;
    }

    /**
     * 高危请求拦截：命中则挂起，否则放行进模型。
     */
    @Around("execution(* com.rag.agent.engine.SpringAiAlibabaAgentEngine.run(..))")
    public Object aroundHighRisk(ProceedingJoinPoint pjp) throws Throwable {
        boolean springAiMode = AgentEngineSettings.MODE_SPRING_AI.equals(settings.engineMode());
        String query = queryOf(pjp.getArgs());
        if (!springAiMode || query == null || !AgentIntentPolicy.isHighRisk(query)) {
            return pjp.proceed();
        }
        String traceId = arg(pjp.getArgs(), 0, String.class);
        Long sessionId = arg(pjp.getArgs(), 1, Long.class);
        String userId = arg(pjp.getArgs(), 2, String.class);
        @SuppressWarnings("unchecked")
        Set<Long> visibleDocIds = (Set<Long>) arg(pjp.getArgs(), 4, Set.class);
        log.info("[AgentApproval] 拦截高危请求 traceId={}, userId={}", traceId, userId);
        return coordinator.suspend(traceId, sessionId, userId, query, visibleDocIds,
                AgentEngineSettings.MODE_SPRING_AI);
    }

    /** 取 run(...) 的第 4 个参数（query）。 */
    private String queryOf(Object[] args) {
        return arg(args, 3, String.class);
    }

    private <T> T arg(Object[] args, int index, Class<T> type) {
        if (args == null || args.length <= index) {
            return null;
        }
        Object v = args[index];
        return type.isInstance(v) ? type.cast(v) : null;
    }
}
