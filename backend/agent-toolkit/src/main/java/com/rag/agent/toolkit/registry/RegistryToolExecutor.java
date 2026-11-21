package com.rag.agent.toolkit.registry;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.service.tool.DefaultToolExecutor;
import dev.langchain4j.service.tool.ToolExecutor;
import com.rag.agent.toolkit.invoke.ToolInvocationAspect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * ============================================================================
 * 注册中心工具执行器 RegistryToolExecutor（P11）
 * ----------------------------------------------------------------------------
 * 薄适配：把 LangChain4j 的调用委托给原生 {@link DefaultToolExecutor}，
 * 工具方法本身是 Spring Bean，调用自动经过 {@code ToolInvocationAspect}
 * （参数校验 → 权限 → 限流 → 埋点）。
 *
 * 异常契约：工具/切面抛出的异常统一包装为 {@link com.rag.agent.toolkit.error.ToolExecutionException}
 * 并序列化为错误 JSON 作为「工具返回」交回模型（模型据此重试或回复用户），
 * 不把堆栈抛穿 Agent 编排链。
 * ============================================================================
 */
public class RegistryToolExecutor implements ToolExecutor {

    private static final Logger log = LoggerFactory.getLogger(RegistryToolExecutor.class);

    private final ToolDescriptor descriptor;

    private final ToolExecutor delegate;

    /**
     * 构造执行器。
     *
     * @param descriptor 工具描述符
     */
    public RegistryToolExecutor(ToolDescriptor descriptor) {
        this.descriptor = descriptor;
        this.delegate = new DefaultToolExecutor(descriptor.bean(), descriptor.method());
    }

    @Override
    public String execute(ToolExecutionRequest request, Object memoryId) {
        // P13：把会话 ID 写入 MDC，切面留痕即可把本次工具调用关联到 agent_session（门禁⑤）。
        String previous = MDC.get(ToolInvocationAspect.MDC_SESSION);
        Long sessionId = parseSessionId(memoryId);
        if (sessionId != null) {
            MDC.put(ToolInvocationAspect.MDC_SESSION, String.valueOf(sessionId));
        }
        try {
            return delegate.execute(request, memoryId);
        } catch (Throwable t) {
            var tee = ToolExceptionMapper.map(descriptor.name(), t);
            log.debug("[ToolCall] 执行器兜底 tool={} type={} message={}",
                    descriptor.name(), tee.errorType().code(), tee.getMessage());
            return tee.toJson();
        } finally {
            if (sessionId != null) {
                if (previous == null) {
                    MDC.remove(ToolInvocationAspect.MDC_SESSION);
                } else {
                    MDC.put(ToolInvocationAspect.MDC_SESSION, previous);
                }
            }
        }
    }

    /**
     * 解析 memoryId 为会话 ID（支持数字与数字字符串），无法解析时返回 null。
     *
     * @param memoryId LangChain4j 传入的 memoryId（本项目中即 agent_session.id）
     * @return 会话 ID 或 null
     */
    private static Long parseSessionId(Object memoryId) {
        if (memoryId == null) {
            return null;
        }
        if (memoryId instanceof Number number) {
            return number.longValue();
        }
        String raw = String.valueOf(memoryId).trim();
        if (raw.isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /** 对应工具描述符。 */
    public ToolDescriptor descriptor() {
        return descriptor;
    }
}