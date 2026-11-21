package com.rag.agent.toolkit.registry;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.service.tool.DefaultToolExecutor;
import dev.langchain4j.service.tool.ToolExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
        try {
            return delegate.execute(request, memoryId);
        } catch (Throwable t) {
            var tee = ToolExceptionMapper.map(descriptor.name(), t);
            log.debug("[ToolCall] 执行器兜底 tool={} type={} message={}",
                    descriptor.name(), tee.errorType().code(), tee.getMessage());
            return tee.toJson();
        }
    }

    /** 对应工具描述符。 */
    public ToolDescriptor descriptor() {
        return descriptor;
    }
}
