package com.rag.agent.engine;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * 引擎模式配置 AgentEngineSettings（rag.agent.engine-mode，Nacos 热刷新）
 * ----------------------------------------------------------------------------
 * 为什么读 Environment 而不是 @RefreshScope Bean：
 *   Nacos 配置刷新只刷新 Environment 中的属性源，不会重建 Bean；
 *   门面每次请求读一次配置，即可实现「改 Nacos → 下一个请求生效」的平滑切换，
 *   且避免 @RefreshScope 代理在 Agent 这种重对象上反复重建。
 *
 * 配置项：
 *   rag.agent.engine-mode          默认 spring-ai-alibaba；可选 self-built（兼容别名见 normalize）
 *   rag.agent.spring-ai.enabled    默认 true；false = 禁用 SpringAI 主线（软回滚开关）
 *   rag.agent.spring-ai.fallback-enabled 默认 true；SpringAI 运行异常时自动回退自研引擎
 */
@Slf4j
@Component
public class AgentEngineSettings {

    /** SpringAI Alibaba 主线引擎标识 */
    public static final String MODE_SPRING_AI = "spring-ai-alibaba";

    /** 自研状态机引擎标识 */
    public static final String MODE_SELF_BUILT = "self-built";

    /** 引擎模式键（Nacos 可热更新） */
    public static final String KEY_MODE = "rag.agent.engine-mode";

    /** SpringAI 主线总开关（软回滚） */
    public static final String KEY_SPRING_AI_ENABLED = "rag.agent.spring-ai.enabled";

    /** SpringAI 异常自动回退开关 */
    public static final String KEY_FALLBACK_ENABLED = "rag.agent.spring-ai.fallback-enabled";

    private final Environment environment;

    public AgentEngineSettings(Environment environment) {
        this.environment = environment;
    }

    /**
     * 当前引擎模式（每次调用实时读取，支持 Nacos 热刷新）。
     *
     * @return 规范化后的引擎标识
     */
    public String engineMode() {
        return normalize(environment.getProperty(KEY_MODE, MODE_SPRING_AI));
    }

    /** SpringAI 主线是否启用（rag.agent.spring-ai.enabled）。 */
    public boolean springAiEnabled() {
        return environment.getProperty(KEY_SPRING_AI_ENABLED, Boolean.class, true);
    }

    /** SpringAI 异常是否自动回退自研引擎（rag.agent.spring-ai.fallback-enabled）。 */
    public boolean fallbackEnabled() {
        return environment.getProperty(KEY_FALLBACK_ENABLED, Boolean.class, true);
    }

    /**
     * 引擎标识规范化（容忍大小写/下划线/常见别名，避免配置写错导致静默路由错误）。
     *
     * @param raw 原始配置值
     * @return spring-ai-alibaba / self-built（未知值按默认主线处理并告警）
     */
    public static String normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            return MODE_SPRING_AI;
        }
        String v = raw.trim().toLowerCase().replace('_', '-');
        return switch (v) {
            case "self-built", "selfbuilt", "self", "state-machine", "statemachine", "legacy", "main-agent" ->
                    MODE_SELF_BUILT;
            case "spring-ai-alibaba", "springai-alibaba", "spring-ai", "springai", "alibaba", "react-agent", "reactagent" ->
                    MODE_SPRING_AI;
            default -> {
                log.warn("[AgentEngine] 未知 engine-mode={}，按默认 {} 处理", raw, MODE_SPRING_AI);
                yield MODE_SPRING_AI;
            }
        };
    }
}
