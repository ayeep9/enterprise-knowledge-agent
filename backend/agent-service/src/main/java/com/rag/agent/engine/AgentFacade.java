package com.rag.agent.engine;

import com.rag.agent.modelpool.ModelRouteContext;
import com.rag.agent.service.agent.MainAgent;
import com.rag.agent.service.agent.ReActLoop;
import com.rag.common.llm.Usage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * ============================================================================
 * Agent 统一门面 AgentFacade（P26 交付物 #1）
 * ----------------------------------------------------------------------------
 * 路由规则（每次请求实时判定，支持 Nacos 热切换，无需重启）：
 *   1. engine-mode=self-built           → 自研状态机；
 *   2. engine-mode=spring-ai-alibaba 且 spring-ai.enabled=true → 主线；
 *   3. 主线不可用（无 ChatModel）或运行异常且 fallback-enabled=true → 自动回退自研；
 *   4. fallback-enabled=false 且主线失败 → 返回明确错误话术（不静默降级）。
 * 统一返回 {@link MainAgent.MainAgentResult}，并在 steps 首位附加 ENGINE 事件，
 * 便于审计日志与前端区分本次请求实际由哪套引擎完成（门禁⑦）。
 */
@Slf4j
@Component
public class AgentFacade {

    private final AgentEngineSettings settings;
    private final SpringAiAlibabaAgentEngine springAiEngine;
    private final SelfBuiltReActAgentEngine selfBuiltEngine;
    private final AgentEngineMetrics metrics;

    public AgentFacade(AgentEngineSettings settings,
                       SpringAiAlibabaAgentEngine springAiEngine,
                       SelfBuiltReActAgentEngine selfBuiltEngine,
                       AgentEngineMetrics metrics) {
        this.settings = settings;
        this.springAiEngine = springAiEngine;
        this.selfBuiltEngine = selfBuiltEngine;
        this.metrics = metrics;
    }

    /** 同步执行（无流式回调）。 */
    public MainAgent.MainAgentResult run(String traceId, Long sessionId, String userId,
                                         String query, Set<Long> visibleDocIds) {
        return run(traceId, sessionId, userId, query, visibleDocIds, null);
    }

    /**
     * 统一入口：按配置路由引擎，失败按开关回退。
     *
     * @param onToken 逐 token 回调（null=同步）
     */
    public MainAgent.MainAgentResult run(String traceId, Long sessionId, String userId,
                                         String query, Set<Long> visibleDocIds,
                                         Consumer<String> onToken) {
        // P28：写入路由上下文（用户/会话标签路由入参），请求结束清理，避免线程池串号
        ModelRouteContext.set(userId, sessionId == null ? null : String.valueOf(sessionId), null);
        try {
            return runRouted(traceId, sessionId, userId, query, visibleDocIds, onToken);
        } finally {
            ModelRouteContext.clear();
        }
    }

    /** 路由上下文已就绪后的真实执行体（P28 抽出，签名与行为不变）。 */
    private MainAgent.MainAgentResult runRouted(String traceId, Long sessionId, String userId,
                                                String query, Set<Long> visibleDocIds,
                                                Consumer<String> onToken) {
        String mode = settings.engineMode();
        if (AgentEngineSettings.MODE_SELF_BUILT.equals(mode) || !settings.springAiEnabled()) {
            log.debug("[AgentFacade] 路由自研引擎 mode={}, springAiEnabled={}", mode, settings.springAiEnabled());
            return tag(runSelfBuilt(traceId, sessionId, userId, query, visibleDocIds, onToken),
                    SelfBuiltReActAgentEngine.ENGINE, false, mode);
        }
        if (!springAiEngine.available()) {
            log.warn("[AgentFacade] SpringAI 引擎不可用（ChatModel 未就绪），回退自研引擎");
            return tag(runSelfBuilt(traceId, sessionId, userId, query, visibleDocIds, onToken),
                    SelfBuiltReActAgentEngine.ENGINE, true, mode);
        }
        try {
            return tag(springAiEngine.run(traceId, sessionId, userId, query, visibleDocIds, onToken),
                    SpringAiAlibabaAgentEngine.ENGINE, false, mode);
        } catch (Exception e) {
            if (!settings.fallbackEnabled()) {
                log.error("[AgentFacade] SpringAI 引擎失败且未开启回退: {}", e.getMessage(), e);
                metrics.recordRun(SpringAiAlibabaAgentEngine.ENGINE, 0, false);
                return new MainAgent.MainAgentResult("Agent 推理失败（SpringAI 引擎）：" + e.getMessage(),
                        List.of(new ReActLoop.ReActStep("ENGINE", Map.of(
                                "engine", SpringAiAlibabaAgentEngine.ENGINE,
                                "fallback", false, "mode", mode))),
                        Usage.EMPTY, null, 0);
            }
            log.warn("[AgentFacade] SpringAI 引擎失败，自动回退自研引擎: {}", e.getMessage());
            return tag(runSelfBuilt(traceId, sessionId, userId, query, visibleDocIds, onToken),
                    SelfBuiltReActAgentEngine.ENGINE, true, mode);
        }
    }

    /**
     * 当前路由状态（健康检查/门禁脚本读取）。
     */
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        String mode = settings.engineMode();
        m.put("mode", mode);
        m.put("springAiEnabled", settings.springAiEnabled());
        m.put("fallbackEnabled", settings.fallbackEnabled());
        m.put("springAiAvailable", springAiEngine.available());
        m.put("activeEngine", AgentEngineSettings.MODE_SELF_BUILT.equals(mode) || !settings.springAiEnabled()
                || !springAiEngine.available()
                ? SelfBuiltReActAgentEngine.ENGINE : SpringAiAlibabaAgentEngine.ENGINE);
        m.put("metrics", metrics.snapshot());
        return m;
    }

    /**
     * 执行自研引擎并按 agent_engine=self-built 独立埋点（门禁⑦：两套引擎都要有指标）。
     * SpringAI 主线在引擎内部自行埋点，此处仅覆盖自研分支，避免重复计数。
     */
    private MainAgent.MainAgentResult runSelfBuilt(String traceId, Long sessionId, String userId,
                                                   String query, Set<Long> visibleDocIds,
                                                   Consumer<String> onToken) {
        long start = System.currentTimeMillis();
        try {
            MainAgent.MainAgentResult result = selfBuiltEngine.run(traceId, sessionId, userId, query,
                    visibleDocIds, onToken);
            metrics.recordRun(SelfBuiltReActAgentEngine.ENGINE, System.currentTimeMillis() - start, true);
            return result;
        } catch (RuntimeException e) {
            metrics.recordRun(SelfBuiltReActAgentEngine.ENGINE, System.currentTimeMillis() - start, false);
            throw e;
        }
    }

    /** 在结果 steps 首位插入 ENGINE 事件（不可变列表安全复制）。 */
    private MainAgent.MainAgentResult tag(MainAgent.MainAgentResult result, String engine,
                                          boolean fallback, String mode) {
        if (result == null) {
            return null;
        }
        List<ReActLoop.ReActStep> steps = new ArrayList<>();
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("engine", engine);
        detail.put("fallback", fallback);
        detail.put("mode", mode);
        // P31：把 P28 模型路由结果带入 ENGINE 事件，网关据此打 model_id 标签与模型维度 SLO 阈值
        String modelId = org.slf4j.MDC.get(com.rag.agent.modelpool.ModelRouteInterceptor.MDC_MODEL_ID);
        detail.put("model", modelId == null || modelId.isBlank() ? "none" : modelId);
        steps.add(new ReActLoop.ReActStep("ENGINE", detail));
        if (result.steps() != null) {
            steps.addAll(result.steps());
        }
        return new MainAgent.MainAgentResult(result.reply(), steps, result.usage(),
                result.approvalId(), result.latencyMs());
    }
}