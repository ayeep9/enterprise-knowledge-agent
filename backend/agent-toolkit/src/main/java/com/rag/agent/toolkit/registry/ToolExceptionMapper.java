package com.rag.agent.toolkit.registry;

import com.rag.agent.toolkit.error.ToolErrorType;
import com.rag.agent.toolkit.error.ToolExecutionException;
import com.rag.common.BizException;

import java.net.SocketTimeoutException;
import java.util.concurrent.TimeoutException;

/**
 * ============================================================================
 * 工具异常统一映射 ToolExceptionMapper（P11）
 * ----------------------------------------------------------------------------
 * 把工具内部/切面/反射调用抛出的任意异常翻译为 {@link ToolExecutionException}：
 *   - 已是标准异常 → 原样返回（保留校验/权限/限流分类）；
 *   - IllegalArgumentException → INVALID_ARGUMENT（JSON 参数无法转换等）；
 *   - TimeoutException / SocketTimeoutException → DOWNSTREAM_TIMEOUT（可重试）；
 *   - 业务异常 BizException → BUSINESS_ERROR；
 *   - 其他 → BUSINESS_ERROR（消息兜底为异常类名，不向模型泄漏堆栈）。
 * ============================================================================
 */
public final class ToolExceptionMapper {

    private ToolExceptionMapper() {
    }

    /**
     * 映射异常。
     *
     * @param toolName 工具名
     * @param throwable 原始异常
     * @return 标准工具异常
     */
    public static ToolExecutionException map(String toolName, Throwable throwable) {
        Throwable cur = throwable;
        for (int depth = 0; depth < 6 && cur != null; depth++) {
            if (cur instanceof ToolExecutionException tee) {
                return tee;
            }
            if (cur instanceof TimeoutException || cur instanceof SocketTimeoutException) {
                return new ToolExecutionException(toolName, ToolErrorType.DOWNSTREAM_TIMEOUT,
                        "工具下游调用超时：" + safeMessage(cur), null, cur);
            }
            if (cur instanceof BizException biz) {
                return new ToolExecutionException(toolName, ToolErrorType.BUSINESS_ERROR,
                        safeMessage(biz), null, biz);
            }
            if (cur instanceof IllegalArgumentException) {
                return new ToolExecutionException(toolName, ToolErrorType.INVALID_ARGUMENT,
                        "工具入参非法：" + safeMessage(cur), null, cur);
            }
            if (cur instanceof Error) {
                break;
            }
            Throwable next = cur.getCause();
            if (next == null || next == cur) {
                break;
            }
            cur = next;
        }
        return new ToolExecutionException(toolName, ToolErrorType.BUSINESS_ERROR,
                "工具执行失败：" + safeMessage(cur == null ? throwable : cur), null, throwable);
    }

    /**
     * 安全取异常消息（空则用类名）。
     *
     * @param t 异常
     * @return 非空文本
     */
    private static String safeMessage(Throwable t) {
        if (t == null) {
            return "unknown";
        }
        String msg = t.getMessage();
        return msg == null || msg.isBlank() ? t.getClass().getSimpleName() : msg;
    }
}
