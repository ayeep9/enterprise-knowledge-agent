package com.rag.agent.metrics;

import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;

import java.lang.reflect.Method;

/**
 * ============================================================================
 * 链路标签 AgentTraceTags（P27 交付物：门禁③ 标签对齐链路）
 * ----------------------------------------------------------------------------
 * 两级落地，避免为了标签强行引入 tracing 依赖：
 *   1) MDC：写 engine-mode / tool-name / approval-status / snapshot-status /
 *      engine-fallback / engine-fallback-reason。gateway 日志 pattern 已含
 *      %X{traceId}，P27 再把这些键加进 pattern，日志平台即可按引擎/工具/审批
 *      过滤检索，并与同一条 traceId 关联；
 *   2) Span tag：若容器内有 io.micrometer.tracing.Tracer（接入 bridge 后自动
 *      出现），用反射给 currentSpan 打同名 tag，Zipkin/SkyWalking/Pinpoint 可按
 *      标签检索。反射是为了「无 tracing 依赖时零 NoClassDefFoundError」。
 *
 * 约束：只做标签，不改变业务返回；任何异常都吞掉（可观测不能影响主流程）。
 * ============================================================================
 */
@Slf4j
@Component
public class AgentTraceTags {

    /** 引擎标签键。 */
    public static final String KEY_ENGINE_MODE = "engine-mode";
    /** 工具标签键。 */
    public static final String KEY_TOOL_NAME = "tool-name";
    /** 审批标签键。 */
    public static final String KEY_APPROVAL_STATUS = "approval-status";
    /** 快照标签键。 */
    public static final String KEY_SNAPSHOT_STATUS = "snapshot-status";
    /** 是否回退标签键。 */
    public static final String KEY_FALLBACK = "engine-fallback";

    private final ApplicationContext applicationContext;

    private volatile Object tracer;

    private volatile boolean tracerResolved;

    public AgentTraceTags(ApplicationContext applicationContext) {
        this.applicationContext = applicationContext;
    }

    /**
     * 写入链路标签（MDC + 可选 Span tag）。
     *
     * @param key   标签名
     * @param value 标签值（null/空不写）
     */
    public void tag(String key, String value) {
        if (key == null || value == null || value.isBlank()) {
            return;
        }
        MDC.put(key, value);
        tagSpan(key, value);
    }

    /**
     * 清理本次请求写入的 MDC 键（Span 由 tracing 框架自行结束，无需手动清理）。
     *
     * @param keys 标签名
     */
    public void clear(String... keys) {
        if (keys == null) {
            return;
        }
        for (String key : keys) {
            if (key != null) {
                MDC.remove(key);
            }
        }
    }

    /** 反射给 currentSpan 打 tag（无 tracing 实现时静默跳过）。 */
    private void tagSpan(String key, String value) {
        Object t = tracer();
        if (t == null) {
            return;
        }
        try {
            Method currentSpan = t.getClass().getMethod("currentSpan");
            Object span = currentSpan.invoke(t);
            if (span == null) {
                return;
            }
            Method tag = span.getClass().getMethod("tag", String.class, String.class);
            tag.invoke(span, key, value);
        } catch (Exception e) {
            log.trace("[AgentTraceTags] span tag 写入跳过 key={}: {}", key, e.getMessage());
        }
    }

    /** 懒解析 Tracer（容器声明了 micrometer-tracing 才存在）。 */
    private Object tracer() {
        if (!tracerResolved) {
            synchronized (this) {
                if (!tracerResolved) {
                    try {
                        Class<?> tracerClass = Class.forName("io.micrometer.tracing.Tracer");
                        tracer = applicationContext.getBeanProvider(tracerClass).getIfAvailable();
                    } catch (Throwable e) {
                        tracer = null;
                    }
                    tracerResolved = true;
                }
            }
        }
        return tracer;
    }
}
