package com.rag.common.error;

import java.lang.reflect.Method;
import java.util.Locale;

/**
 * ============================================================================
 * P14 AI 异常分类器 AiErrorCodeMapper
 * ----------------------------------------------------------------------------
 * 目标：把「任意 Throwable」稳定映射到 {@link AiErrorCodeEnum}，供桥接异常翻译器、
 * 健康探针、日志与监控共用同一套 code。
 *
 * 分类顺序（先具体后笼统，避免被 cause 链上的通用超时/IO 覆盖）：
 *   1. 已是 {@link AiErrorCodeException} → 直接取码；
 *   2. 工具异常（P11 ToolExecutionException，按 errorType() 反射取原字符串）→ 63xx；
 *   3. 会话异常（P13 消息契约：会话不存在/已过期/无权访问/压缩超时）→ 64xx；
 *   4. 超时类（Timeout / SocketTimeout / 类名含 Timeout）→ MODEL_TIMEOUT；
 *   5. HTTP 状态类（401/403 → 鉴权；404 → 路径/模型不存在；429 → 限流；5xx → 不可用；400 → 请求非法）；
 *   6. 连接类（ConnectException / IOException / 连接拒绝 / 网络不可达）→ MODEL_UNAVAILABLE；
 *   7. LangChain4j 异常（InvalidRequestException / TimeoutException / RetriableException）→ 对应模型码；
 *   8. 其余 → MODEL_UNKNOWN。
 *
 * 约束：本类不改 P11/P12/P13 业务代码，仅按「既有 errorType 契约 + 既有异常消息」做只读映射；
 * 工具类 type 与 P11 ToolErrorType 的 code() 完全一致，因此 P12 审计表 error_type 可直接反查。
 * ============================================================================
 */
public final class AiErrorCodeMapper {

    private AiErrorCodeMapper() {
    }

    /**
     * 分类任意异常。
     *
     * @param error 原始异常（可为 null）
     * @return 永远非 null 的统一码
     */
    public static AiErrorCodeEnum classify(Throwable error) {
        if (error == null) {
            return AiErrorCodeEnum.MODEL_UNKNOWN;
        }

        AiErrorCodeEnum direct = directCode(error);
        if (direct != null) {
            return direct;
        }

        AiErrorCodeEnum tool = toolCode(error);
        if (tool != null) {
            return tool;
        }

        AiErrorCodeEnum session = sessionCode(error);
        if (session != null) {
            return session;
        }

        AiErrorCodeEnum timeout = timeoutCode(error);
        if (timeout != null) {
            return timeout;
        }

        AiErrorCodeEnum http = httpCode(error);
        if (http != null) {
            return http;
        }

        AiErrorCodeEnum network = networkCode(error);
        if (network != null) {
            return network;
        }

        return AiErrorCodeEnum.MODEL_UNKNOWN;
    }

    /**
     * 按 P11/P12 既有 error_type 字符串反查（审计记录聚合用）。
     *
     * @param errorType 既有类型字符串（INVALID_ARGUMENT / FORBIDDEN / ...）
     * @return 命中枚举；未命中返回 {@code null}
     */
    public static AiErrorCodeEnum fromLegacyType(String errorType) {
        return AiErrorCodeEnum.fromType(errorType);
    }

    /**
     * 读取异常链上第一个 {@link AiErrorCodeException}。
     *
     * @param error 异常
     * @return 统一码或 null
     */
    private static AiErrorCodeEnum directCode(Throwable error) {
        for (Throwable cur = error; cur != null; cur = next(cur)) {
            if (cur instanceof AiErrorCodeException aiError) {
                return aiError.errorCode();
            }
        }
        return null;
    }

    /**
     * 工具异常：按类名 + errorType() 反射映射（不引入 agent-toolkit 依赖，避免模块反向耦合）。
     */
    private static AiErrorCodeEnum toolCode(Throwable error) {
        for (Throwable cur = error; cur != null; cur = next(cur)) {
            String simpleName = cur.getClass().getSimpleName();
            if (!"ToolExecutionException".equals(simpleName)) {
                continue;
            }
            String type = reflectErrorType(cur);
            if (type != null) {
                AiErrorCodeEnum mapped = AiErrorCodeEnum.fromType(type);
                if (mapped != null) {
                    return mapped;
                }
            }
            String message = safeMessage(cur);
            AiErrorCodeEnum byMessage = toolCodeByMessage(message);
            return byMessage == null ? AiErrorCodeEnum.TOOL_BUSINESS_ERROR : byMessage;
        }
        return null;
    }

    /**
     * 会话异常：P13 的会话不存在/过期/越权/压缩降级消息契约。
     */
    private static AiErrorCodeEnum sessionCode(Throwable error) {
        for (Throwable cur = error; cur != null; cur = next(cur)) {
            String message = safeMessage(cur);
            if (message.contains("会话已过期")) {
                return AiErrorCodeEnum.SESSION_EXPIRED;
            }
            if (message.contains("无权访问会话")) {
                return AiErrorCodeEnum.SESSION_FORBIDDEN;
            }
            if (message.contains("会话不存在")) {
                return AiErrorCodeEnum.SESSION_NOT_FOUND;
            }
            if (message.contains("压缩超时") || message.contains("压缩失败")) {
                return AiErrorCodeEnum.SESSION_COMPRESS_DEGRADED;
            }
        }
        return null;
    }

    /**
     * 超时类异常。
     */
    private static AiErrorCodeEnum timeoutCode(Throwable error) {
        for (Throwable cur = error; cur != null; cur = next(cur)) {
            String name = cur.getClass().getSimpleName();
            if (cur instanceof java.util.concurrent.TimeoutException
                    || name.contains("Timeout")
                    || name.contains("timed out")) {
                return AiErrorCodeEnum.MODEL_TIMEOUT;
            }
        }
        return null;
    }

    /**
     * HTTP 状态码映射（依据异常类名 + 消息中的状态码，避免强依赖具体客户端实现）。
     */
    private static AiErrorCodeEnum httpCode(Throwable error) {
        for (Throwable cur = error; cur != null; cur = next(cur)) {
            // 用全限定名：WebClientResponseException 的 5xx 子类 SimpleName 是 InternalServerError，
            // 只查 SimpleName 会漏判 500/502 等（P15 流式 error 事件实测暴露）。
            String name = cur.getClass().getName();
            boolean httpLike = name.contains("HttpClientError")
                    || name.contains("HttpServerError")
                    || name.contains("WebClientResponse")
                    || name.contains("HttpStatusCode")
                    || name.contains("NonTransientAi")
                    || name.contains("TransientAi");
            if (!httpLike) {
                continue;
            }
            int status = statusCode(safeMessage(cur));
            if (status == 401 || status == 403) {
                return AiErrorCodeEnum.MODEL_AUTH_FAILED;
            }
            if (status == 404) {
                return AiErrorCodeEnum.MODEL_NOT_FOUND;
            }
            if (status == 429) {
                return AiErrorCodeEnum.MODEL_RATE_LIMITED;
            }
            if (status >= 500 && status <= 599) {
                return AiErrorCodeEnum.MODEL_UNAVAILABLE;
            }
            if (status >= 400 && status <= 499) {
                return AiErrorCodeEnum.MODEL_INVALID_REQUEST;
            }
        }
        return null;
    }

    /**
     * 连接/网络类异常。
     */
    private static AiErrorCodeEnum networkCode(Throwable error) {
        for (Throwable cur = error; cur != null; cur = next(cur)) {
            String name = cur.getClass().getSimpleName();
            String message = safeMessage(cur).toLowerCase(Locale.ROOT);
            if (cur instanceof java.net.ConnectException
                    || cur instanceof java.net.UnknownHostException
                    || cur instanceof java.io.IOException
                    || name.contains("Connection")
                    || message.contains("connection refused")
                    || message.contains("connection reset")
                    || message.contains("no route to host")) {
                return AiErrorCodeEnum.MODEL_UNAVAILABLE;
            }
        }
        return null;
    }

    /**
     * 工具消息兜底映射（仅当异常类型可识别为工具异常且无 errorType 时使用）。
     */
    private static AiErrorCodeEnum toolCodeByMessage(String message) {
        if (message.contains("工具入参非法")) {
            return AiErrorCodeEnum.TOOL_INVALID_ARGUMENT;
        }
        if (message.contains("无权访问") || message.contains("无权限")) {
            return AiErrorCodeEnum.TOOL_FORBIDDEN;
        }
        if (message.contains("调用过于频繁")) {
            return AiErrorCodeEnum.TOOL_RATE_LIMITED;
        }
        if (message.contains("已被配置关闭")) {
            return AiErrorCodeEnum.TOOL_DISABLED;
        }
        if (message.contains("下游调用超时")) {
            return AiErrorCodeEnum.TOOL_DOWNSTREAM_TIMEOUT;
        }
        if (message.contains("工具执行失败")) {
            return AiErrorCodeEnum.TOOL_BUSINESS_ERROR;
        }
        return null;
    }

    /**
     * 反射读取 P11 ToolExecutionException#errorType()，再取枚举的 code()。
     */
    private static String reflectErrorType(Throwable error) {
        try {
            Method method = error.getClass().getMethod("errorType");
            Object value = method.invoke(error);
            if (value == null) {
                return null;
            }
            try {
                Method codeMethod = value.getClass().getMethod("code");
                Object code = codeMethod.invoke(value);
                return code == null ? value.toString() : code.toString();
            } catch (NoSuchMethodException ignored) {
                return value.toString();
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return null;
        }
    }

    /**
     * 从消息中提取 3 位 HTTP 状态码。
     */
    private static int statusCode(String message) {
        for (int i = 0; i + 2 < message.length(); i++) {
            char a = message.charAt(i);
            char b = message.charAt(i + 1);
            char c = message.charAt(i + 2);
            if ((a == '4' || a == '5') && Character.isDigit(b) && Character.isDigit(c)) {
                boolean boundaryBefore = i == 0 || !Character.isDigit(message.charAt(i - 1));
                boolean boundaryAfter = i + 3 >= message.length() || !Character.isDigit(message.charAt(i + 3));
                if (boundaryBefore && boundaryAfter) {
                    return (a - '0') * 100 + (b - '0') * 10 + (c - '0');
                }
            }
        }
        return -1;
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null ? "" : message;
    }

    private static Throwable next(Throwable current) {
        Throwable cause = current.getCause();
        return cause == null || cause == current ? null : cause;
    }
}
