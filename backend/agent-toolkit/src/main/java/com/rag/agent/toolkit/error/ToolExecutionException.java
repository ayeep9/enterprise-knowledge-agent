package com.rag.agent.toolkit.error;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 工具调用标准异常 ToolExecutionException（P11）
 * ----------------------------------------------------------------------------
 * 统一异常契约：工具内部异常、切面校验失败、权限/限流拦截全部包装为本异常，
 * 由 ToolExecutor 适配为「错误 JSON」回传给 LangChain4j Agent（模型据此决策），
 * 同时在日志/留痕中保留分类、工具名与耗时。
 *
 * 注意：错误 JSON 只暴露类型/提示/是否可重试，不透出堆栈与内部类名。
 * ============================================================================
 */
public class ToolExecutionException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** 工具名 */
    private final String toolName;

    /** 错误分类 */
    private final ToolErrorType errorType;

    /** 附加上下文（脱敏后的入参摘要等） */
    private final Map<String, Object> context;

    /**
     * 构造标准异常。
     *
     * @param toolName  工具名
     * @param errorType 错误分类
     * @param message   面向模型/调用方的提示（不含堆栈）
     */
    public ToolExecutionException(String toolName, ToolErrorType errorType, String message) {
        this(toolName, errorType, message, null, null);
    }

    /**
     * 构造标准异常（保留原始异常，供日志排查；不会透出给模型）。
     *
     * @param toolName  工具名
     * @param errorType 错误分类
     * @param message   面向模型/调用方的提示
     * @param context   脱敏上下文（可空）
     * @param cause     原始异常（可空）
     */
    public ToolExecutionException(String toolName, ToolErrorType errorType, String message,
                                  Map<String, Object> context, Throwable cause) {
        super(message, cause);
        this.toolName = toolName;
        this.errorType = errorType;
        this.context = context == null ? Map.of() : new LinkedHashMap<>(context);
    }

    /** 工具名。 */
    public String toolName() {
        return toolName;
    }

    /** 错误分类。 */
    public ToolErrorType errorType() {
        return errorType;
    }

    /** 脱敏上下文（只读副本）。 */
    public Map<String, Object> context() {
        return Map.copyOf(context);
    }

    /**
     * 转换为模型可读的错误 JSON（单行，字段固定，便于模型解析）。
     *
     * @return 形如 {"ok":false,"tool":"x","error":{"type":"FORBIDDEN","message":"...","retryable":false}}
     */
    public String toJson() {
        StringBuilder sb = new StringBuilder(160);
        sb.append("{\"ok\":false,\"tool\":\"").append(escape(toolName))
                .append("\",\"error\":{\"type\":\"").append(errorType.code())
                .append("\",\"message\":\"").append(escape(getMessage()))
                .append("\",\"retryable\":").append(errorType.retryable()).append("}}");
        return sb.toString();
    }

    /**
     * JSON 字符串转义（只处理必要字符，避免引入额外依赖）。
     *
     * @param s 原文
     * @return 转义后文本
     */
    public static String escape(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }
}
