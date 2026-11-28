package com.rag.agent.metrics;

import com.rag.agent.engine.AgentEngineSettings;
import com.rag.agent.service.agent.MainAgent;
import com.rag.agent.service.agent.ReActLoop;
import com.rag.rag.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 指标切面 AgentMetricsAspect（P27 交付物 2）
 * ----------------------------------------------------------------------------
 * 拦截点（全部通过切面，不改 AgentFacade/工具/审批/快照实现——硬约束 6）：
 *   1. AgentFacade.run(..)          双引擎入口：engine 从结果 steps[0] 的 ENGINE
 *                                   事件解析（与门禁⑦ 前端展示同一事实源）；
 *   2. Tool+.execute(..)            工具调用：tool-name 取 Tool#name()；
 *   3. HumanApprovalService.createRequest/approve/reject  审批节点；
 *   4. AgentSnapshotService.savePending/markResumed/markRejected  快照节点。
 *
 * 计数纪律（门禁④ 双引擎隔离且不重复）：
 *   - AgentFacade.run 5 参重载内部 self-invoke 6 参重载，不经过 AOP 代理，
 *     因此两个签名各拦一次也只会按「一次外部调用」计一次；
 *   - engine 以实际执行结果为准（回退时记 self-built，并由 fallback 标签体现）；
 *   - 与 P26 的 rag_agent_engine_* 指标是两套命名，互不覆盖。
 *
 * 关闭态：rag.agent.metrics.enabled=false 时所有 advice 入口直接 proceed，
 * 不取时间戳、不写 MDC、不碰 registry（硬约束 4 零损耗）。
 * ============================================================================
 */
@Slf4j
@Aspect
@Component
public class AgentMetricsAspect {

    private final AgentMetricsService metrics;
    private final AgentTraceTags traceTags;
    private final AgentEngineSettings engineSettings;

    /** P31：空间解析（可选注入——单测直接 new 三参构造时保持旧兜底逻辑）。 */
    @Autowired(required = false)
    private ToolSpaceResolver spaceResolver;

    public AgentMetricsAspect(AgentMetricsService metrics, AgentTraceTags traceTags,
                              AgentEngineSettings engineSettings) {
        this.metrics = metrics;
        this.traceTags = traceTags;
        this.engineSettings = engineSettings;
    }

    /**
     * 双引擎入口埋点。
     *
     * @param pjp 连接点
     * @return 原方法返回值
     * @throws Throwable 原方法异常
     */
    @Around("execution(* com.rag.agent.engine.AgentFacade.run(..))")
    public Object aroundRun(ProceedingJoinPoint pjp) throws Throwable {
        if (!metrics.enabled()) {
            return pjp.proceed();
        }
        String mode = engineSettings.engineMode();
        String planned = plannedEngine(mode);
        traceTags.tag(AgentTraceTags.KEY_ENGINE_MODE, planned);
        String previousEngine = MDC.get(AgentTraceTags.KEY_ENGINE_MODE);
        long start = System.nanoTime();
        try {
            Object result = pjp.proceed();
            String actualEngine = resolveEngine(result, planned);
            boolean fallback = !actualEngine.equals(planned);
            traceTags.tag(AgentTraceTags.KEY_ENGINE_MODE, actualEngine);
            traceTags.tag(AgentTraceTags.KEY_FALLBACK, Boolean.toString(fallback));
            metrics.recordRun(actualEngine, mode, true, elapsedMs(start));
            return result;
        } catch (Throwable t) {
            metrics.recordRun(planned, mode, false, elapsedMs(start));
            throw t;
        } finally {
            // 只在本次 advice 引入了标签时清理，避免破坏外层（如嵌套流式调用）上下文
            if (previousEngine == null || previousEngine.isBlank()) {
                traceTags.clear(AgentTraceTags.KEY_ENGINE_MODE);
            } else {
                traceTags.tag(AgentTraceTags.KEY_ENGINE_MODE, previousEngine);
            }
            traceTags.clear(AgentTraceTags.KEY_FALLBACK);
        }
    }

    /**
     * 工具调用埋点（Tool 接口所有实现）。
     *
     * @param pjp 连接点
     * @return 原方法返回值
     * @throws Throwable 原方法异常
     */
    @Around("execution(* com.rag.rag.tool.Tool+.execute(..))")
    public Object aroundTool(ProceedingJoinPoint pjp) throws Throwable {
        if (!metrics.enabled()) {
            return pjp.proceed();
        }
        String toolName = toolName(pjp);
        traceTags.tag(AgentTraceTags.KEY_TOOL_NAME, toolName);
        String engine = currentEngine();
        String space = spaceOf(pjp);
        String inputSummary = summarize(argsOf(pjp));
        long start = System.nanoTime();
        try {
            Object result = pjp.proceed();
            long cost = elapsedMs(start);
            metrics.recordTool(toolName, engine, space, true, cost);
            log.info("[ToolDetail] tool={} engine={} tenant={} space={} ok=true cost={}ms input={} output={}",
                    toolName, engine, AgentMetricsService.tenant(), space, cost,
                    inputSummary, summarize(result));
            return result;
        } catch (Throwable t) {
            long cost = elapsedMs(start);
            String errorType = t.getClass().getSimpleName();
            metrics.recordTool(toolName, engine, space, false, cost);
            metrics.recordToolError(toolName, engine, space, errorType);
            log.warn("[ToolDetail] tool={} engine={} tenant={} space={} ok=false cost={}ms errorType={} "
                            + "message={} input={}",
                    toolName, engine, AgentMetricsService.tenant(), space, cost, errorType,
                    summarize(t.getMessage()), inputSummary);
            throw t;
        } finally {
            traceTags.clear(AgentTraceTags.KEY_TOOL_NAME);
        }
    }

    /**
     * 审批创建埋点。
     *
     * @param pjp 连接点
     * @return 原方法返回值
     * @throws Throwable 原方法异常
     */
    @Around("execution(* com.rag.agent.service.agent.HumanApprovalService.createRequest(..))")
    public Object aroundApprovalCreate(ProceedingJoinPoint pjp) throws Throwable {
        return aroundApproval(pjp, "created");
    }

    /**
     * 审批通过埋点。
     *
     * @param pjp 连接点
     * @return 原方法返回值
     * @throws Throwable 原方法异常
     */
    @Around("execution(* com.rag.agent.service.agent.HumanApprovalService.approve(..))")
    public Object aroundApprovalApprove(ProceedingJoinPoint pjp) throws Throwable {
        return aroundApproval(pjp, "approved");
    }

    /**
     * 审批拒绝埋点。
     *
     * @param pjp 连接点
     * @return 原方法返回值
     * @throws Throwable 原方法异常
     */
    @Around("execution(* com.rag.agent.service.agent.HumanApprovalService.reject(..))")
    public Object aroundApprovalReject(ProceedingJoinPoint pjp) throws Throwable {
        return aroundApproval(pjp, "rejected");
    }

    /**
     * 快照挂起埋点。
     *
     * @param pjp 连接点
     * @return 原方法返回值
     * @throws Throwable 原方法异常
     */
    @Around("execution(* com.rag.agent.engine.AgentSnapshotService.savePending(..))")
    public Object aroundSnapshotPending(ProceedingJoinPoint pjp) throws Throwable {
        return aroundSnapshot(pjp, "pending");
    }

    /**
     * 快照恢复埋点（仅 CAS 成功计数）。
     *
     * @param pjp 连接点
     * @return 原方法返回值
     * @throws Throwable 原方法异常
     */
    @Around("execution(* com.rag.agent.engine.AgentSnapshotService.markResumed(..))")
    public Object aroundSnapshotResumed(ProceedingJoinPoint pjp) throws Throwable {
        return aroundSnapshotTransition(pjp, "resumed");
    }

    /**
     * 快照拒绝埋点（仅状态迁移成功计数）。
     *
     * @param pjp 连接点
     * @return 原方法返回值
     * @throws Throwable 原方法异常
     */
    @Around("execution(* com.rag.agent.engine.AgentSnapshotService.markRejected(..))")
    public Object aroundSnapshotRejected(ProceedingJoinPoint pjp) throws Throwable {
        return aroundSnapshotTransition(pjp, "rejected");
    }

    /** 审批统一处理：成功按节点状态计数，异常记 error。 */
    private Object aroundApproval(ProceedingJoinPoint pjp, String status) throws Throwable {
        if (!metrics.enabled()) {
            return pjp.proceed();
        }
        traceTags.tag(AgentTraceTags.KEY_APPROVAL_STATUS, status);
        try {
            Object result = pjp.proceed();
            metrics.recordApproval(status);
            return result;
        } catch (Throwable t) {
            metrics.recordApproval("error");
            throw t;
        } finally {
            traceTags.clear(AgentTraceTags.KEY_APPROVAL_STATUS);
        }
    }

    /** 快照统一处理（savePending 必然产生一次 pending 计数）。 */
    private Object aroundSnapshot(ProceedingJoinPoint pjp, String status) throws Throwable {
        if (!metrics.enabled()) {
            return pjp.proceed();
        }
        traceTags.tag(AgentTraceTags.KEY_SNAPSHOT_STATUS, status);
        try {
            Object result = pjp.proceed();
            metrics.recordSnapshot(status);
            return result;
        } finally {
            traceTags.clear(AgentTraceTags.KEY_SNAPSHOT_STATUS);
        }
    }

    /** 快照状态迁移（boolean 返回：true 才计数，避免重复续跑虚增）。 */
    private Object aroundSnapshotTransition(ProceedingJoinPoint pjp, String status) throws Throwable {
        if (!metrics.enabled()) {
            return pjp.proceed();
        }
        traceTags.tag(AgentTraceTags.KEY_SNAPSHOT_STATUS, status);
        try {
            Object result = pjp.proceed();
            if (Boolean.TRUE.equals(result)) {
                metrics.recordSnapshot(status);
            }
            return result;
        } finally {
            traceTags.clear(AgentTraceTags.KEY_SNAPSHOT_STATUS);
        }
    }

    /** 按配置推断计划执行的引擎（回退前）。 */
    private String plannedEngine(String mode) {
        if (AgentEngineSettings.MODE_SELF_BUILT.equals(mode) || !engineSettings.springAiEnabled()) {
            return AgentEngineSettings.MODE_SELF_BUILT;
        }
        return AgentEngineSettings.MODE_SPRING_AI;
    }

    /** 从结果 steps[0] 的 ENGINE 事件解析实际引擎（解析失败回退计划值）。 */
    private String resolveEngine(Object result, String planned) {
        if (!(result instanceof MainAgent.MainAgentResult r) || r.steps() == null || r.steps().isEmpty()) {
            return planned;
        }
        List<ReActLoop.ReActStep> steps = r.steps();
        for (ReActLoop.ReActStep step : steps) {
            if (step != null && "ENGINE".equals(step.type()) && step.detail() != null) {
                Map<String, Object> detail = step.detail();
                Object engine = detail.get("engine");
                if (engine != null && !engine.toString().isBlank()) {
                    return engine.toString();
                }
            }
        }
        return planned;
    }

    /** 工具名（优先 Tool#name()，异常回退 target 类名）。 */
    private String toolName(ProceedingJoinPoint pjp) {
        Object target = pjp.getTarget();
        if (target instanceof Tool tool) {
            try {
                String name = tool.name();
                if (name != null && !name.isBlank()) {
                    return name;
                }
            } catch (RuntimeException ignored) {
                // 名称读取失败不阻断调用
            }
        }
        return target == null ? "unknown" : target.getClass().getSimpleName();
    }

    /** 当前引擎（工具/审批发生在引擎调用线程内，读 MDC 即可）。 */
    private String currentEngine() {
        String engine = MDC.get(AgentTraceTags.KEY_ENGINE_MODE);
        return engine == null || engine.isBlank() ? plannedEngine(engineSettings.engineMode()) : engine;
    }

    /** 取工具入参 Map（Tool#execute(Map) 的唯一实参）。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> argsOf(ProceedingJoinPoint pjp) {
        Object[] args = pjp.getArgs();
        return args != null && args.length > 0 && args[0] instanceof Map<?, ?> map
                ? (Map<String, Object>) map : Map.of();
    }

    /**
     * 从入参解析空间维度（P31）。
     *
     * <p>优先交给 {@link ToolSpaceResolver}：它支持 docId 反查 kb_id、请求级 MDC、
     * 可见文档集合；解析器未装配时退回原来的 spaceId/kbId 直取，保证单测与降级可用。</p>
     */
    private String spaceOf(ProceedingJoinPoint pjp) {
        Map<String, Object> args = argsOf(pjp);
        if (spaceResolver != null) {
            return spaceResolver.resolve(args);
        }
        Object space = args.get("spaceId");
        if (space == null || space.toString().isBlank()) {
            space = args.get("kbId");
        }
        return space == null || space.toString().isBlank() ? "unknown" : space.toString().trim();
    }

    /** 入参/出参摘要（单行、截断，避免日志膨胀与换行注入）。 */
    private static String summarize(Object value) {
        if (value == null) {
            return "null";
        }
        String text = String.valueOf(value).replaceAll("\\s+", " ");
        return text.length() <= 300 ? text : text.substring(0, 300) + "...";
    }

    /** 纳秒差转毫秒。 */
    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }
}
