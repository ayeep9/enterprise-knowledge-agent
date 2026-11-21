package com.rag.common.error;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * P14 全链路 AI 异常码统一枚举 AiErrorCodeEnum
 * ----------------------------------------------------------------------------
 * 背景：P10 桥接、P11 工具、P12 限流审计、P13 会话各自有零散的错误文本/类型字符串，
 * 日志、返回体、审计记录无法用同一套 code 聚合告警。本枚举把 AI 链路的可预期异常
 * 收敛为「code + category + type + message + retryable + alertLevel」六元组：
 *
 *   - code       ：稳定数值码（6xxx 区间，前端/告警按码分支，禁止复用、禁止改号）；
 *   - category   ：大类（MODEL 模型 / BRIDGE 桥接 / TOOL 工具 / SESSION 会话 / PARAM 参数）；
 *   - type       ：稳定机器名；工具类沿用 P11 ToolErrorType 的原字符串（INVALID_ARGUMENT /
 *                  FORBIDDEN / RATE_LIMITED / TOOL_DISABLED / BUSINESS_ERROR / DOWNSTREAM_TIMEOUT），
 *                  因此 P12 审计表 error_type 无需 Schema 变更即可反查 code；
 *   - message    ：面向用户的默认提示（不含堆栈、不含上游原始 body）；
 *   - retryable  ：是否建议重试（仅提示，不自动重试）；
 *   - alertLevel ：告警级别（INFO / WARN / ERROR），供监控面板分级。
 *
 * 兼容约定：本枚举是「新增公共契约」，不替换 {@link com.rag.common.ErrorCode}（HTTP 业务码）。
 *   ErrorCode 面向接口响应（1xxx–9xxx），AiErrorCodeEnum 面向 AI 链路内部诊断与审计聚合；
 *   两者通过 {@link AiErrorCodeException} 显式桥接，避免污染既有接口契约。
 * ============================================================================
 */
public enum AiErrorCodeEnum {

    // ---- 61xx 模型类（底层 Spring AI / OpenAI 兼容端点）----
    /** 模型调用超时（读超时 / 连接超时 / Future 探测超时）。 */
    MODEL_TIMEOUT(6101, "MODEL", "MODEL_TIMEOUT", "模型调用超时", true, "WARN"),
    /** 模型鉴权失败（401/403：API Key 缺失、无效或权限不足）。 */
    MODEL_AUTH_FAILED(6102, "MODEL", "MODEL_AUTH_FAILED", "模型鉴权失败（API Key 无效或权限不足）", false, "ERROR"),
    /** 模型或接口路径不存在（404：model 名错误 / baseUrl 重复拼接 /v1 等）。 */
    MODEL_NOT_FOUND(6103, "MODEL", "MODEL_NOT_FOUND", "模型或接口路径不存在（检查 model 名与 baseUrl 拼接）", false, "ERROR"),
    /** 模型服务限流（429）。 */
    MODEL_RATE_LIMITED(6104, "MODEL", "MODEL_RATE_LIMITED", "模型服务限流，请稍后重试", true, "WARN"),
    /** 模型服务不可用（连接拒绝 / 5xx / 网络中断）。 */
    MODEL_UNAVAILABLE(6105, "MODEL", "MODEL_UNAVAILABLE", "模型服务不可用", true, "ERROR"),
    /** 模型请求非法（400：参数越界、消息格式错误）。 */
    MODEL_INVALID_REQUEST(6106, "MODEL", "MODEL_INVALID_REQUEST", "模型请求非法（参数或消息格式不被接受）", false, "ERROR"),
    /** 模型响应无法解析（协议不兼容 / 非 OpenAI 兼容返回体）。 */
    MODEL_RESPONSE_INVALID(6107, "MODEL", "MODEL_RESPONSE_INVALID", "模型响应无法解析（协议不兼容）", false, "ERROR"),
    /** 未归类的模型异常（兜底，避免空 code）。 */
    MODEL_UNKNOWN(6199, "MODEL", "MODEL_UNKNOWN", "模型调用失败（未归类的异常）", false, "ERROR"),

    // ---- 62xx 桥接层 ----
    /** 桥接熔断打开，冷却期内走原生 Spring AI 或直接拒绝。 */
    BRIDGE_CIRCUIT_OPEN(6201, "BRIDGE", "BRIDGE_CIRCUIT_OPEN", "桥接熔断已打开（连续失败达阈值，冷却中）", true, "WARN"),
    /** 健康探针被配置关闭（非故障，仅表示未探测）。 */
    BRIDGE_PROBE_DISABLED(6202, "BRIDGE", "BRIDGE_PROBE_DISABLED", "模型健康探针已关闭（ai.bridge.probe.enabled=false）", false, "INFO"),

    // ---- 63xx 工具类（type 与 P11 ToolErrorType 原字符串完全一致，审计可直接反查）----
    /** 工具入参缺失/类型不符/正则或范围校验失败。 */
    TOOL_INVALID_ARGUMENT(6301, "TOOL", "INVALID_ARGUMENT", "工具入参非法", false, "WARN"),
    /** 工具权限不足（白名单 / doc:read 等业务权限）。 */
    TOOL_FORBIDDEN(6302, "TOOL", "FORBIDDEN", "无权调用该工具或访问目标资源", false, "WARN"),
    /** 工具调用触发限流。 */
    TOOL_RATE_LIMITED(6303, "TOOL", "RATE_LIMITED", "工具调用过于频繁，请稍后重试", true, "WARN"),
    /** 工具被注解或 Nacos 配置关闭。 */
    TOOL_DISABLED(6304, "TOOL", "TOOL_DISABLED", "工具已被配置关闭", false, "INFO"),
    /** 工具业务代码抛出的异常。 */
    TOOL_BUSINESS_ERROR(6305, "TOOL", "BUSINESS_ERROR", "工具执行失败", false, "ERROR"),
    /** 工具下游依赖超时。 */
    TOOL_DOWNSTREAM_TIMEOUT(6306, "TOOL", "DOWNSTREAM_TIMEOUT", "工具下游调用超时", true, "WARN"),

    // ---- 64xx 会话/记忆 ----
    /** 会话不存在。 */
    SESSION_NOT_FOUND(6401, "SESSION", "SESSION_NOT_FOUND", "会话不存在", false, "WARN"),
    /** 会话已过期（TTL）。 */
    SESSION_EXPIRED(6402, "SESSION", "SESSION_EXPIRED", "会话已过期，请重新创建", false, "INFO"),
    /** 非归属用户访问他人会话。 */
    SESSION_FORBIDDEN(6403, "SESSION", "SESSION_FORBIDDEN", "无权访问该会话", false, "WARN"),
    /** 记忆压缩失败但已降级（不阻断对话）。 */
    SESSION_COMPRESS_DEGRADED(6404, "SESSION", "SESSION_COMPRESS_DEGRADED", "记忆压缩失败，已降级为不压缩", true, "WARN"),

    // ---- 65xx 参数/配置 ----
    /** 通用参数非法（非工具入参，如探测超时越界、URL 为空）。 */
    PARAM_INVALID(6501, "PARAM", "PARAM_INVALID", "请求参数非法", false, "WARN");

    /** 业务码（6xxx，稳定不可复用）。 */
    private final int code;

    /** 大类：MODEL / BRIDGE / TOOL / SESSION / PARAM。 */
    private final String category;

    /** 稳定机器名（工具类与 P11 ToolErrorType 对齐）。 */
    private final String type;

    /** 默认提示语（面向用户，不含堆栈）。 */
    private final String message;

    /** 是否建议重试（仅提示）。 */
    private final boolean retryable;

    /** 告警级别：INFO / WARN / ERROR。 */
    private final String alertLevel;

    AiErrorCodeEnum(int code, String category, String type, String message, boolean retryable, String alertLevel) {
        this.code = code;
        this.category = category;
        this.type = type;
        this.message = message;
        this.retryable = retryable;
        this.alertLevel = alertLevel;
    }

    /** 业务码。 */
    public int getCode() {
        return code;
    }

    /** 大类。 */
    public String getCategory() {
        return category;
    }

    /** 稳定机器名。 */
    public String getType() {
        return type;
    }

    /** 默认提示语。 */
    public String getMessage() {
        return message;
    }

    /** 是否建议重试。 */
    public boolean isRetryable() {
        return retryable;
    }

    /** 告警级别。 */
    public String getAlertLevel() {
        return alertLevel;
    }

    /**
     * 按 code 反查枚举。
     *
     * @param code 业务码
     * @return 命中枚举；未命中返回 {@code null}
     */
    public static AiErrorCodeEnum of(int code) {
        for (AiErrorCodeEnum item : values()) {
            if (item.code == code) {
                return item;
            }
        }
        return null;
    }

    /**
     * 按 type 反查枚举（大小写不敏感；工具类兼容 P11 原字符串）。
     *
     * @param type 机器名
     * @return 命中枚举；未命中返回 {@code null}
     */
    public static AiErrorCodeEnum fromType(String type) {
        if (type == null || type.isBlank()) {
            return null;
        }
        String normalized = type.trim();
        for (AiErrorCodeEnum item : values()) {
            if (item.type.equalsIgnoreCase(normalized)) {
                return item;
            }
        }
        return null;
    }

    /**
     * 枚举转结构化视图（日志 / 返回体 / 监控面板统一字段）。
     *
     * @return 有序 Map（code/category/type/message/retryable/alertLevel）
     */
    public Map<String, Object> toView() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("code", code);
        view.put("category", category);
        view.put("type", type);
        view.put("message", message);
        view.put("retryable", retryable);
        view.put("alertLevel", alertLevel);
        return view;
    }

    /**
     * 全量码表（自检接口 / 文档生成用）。
     *
     * @return 不可变视图列表
     */
    public static List<Map<String, Object>> catalog() {
        List<Map<String, Object>> list = new ArrayList<>(values().length);
        for (AiErrorCodeEnum item : values()) {
            list.add(item.toView());
        }
        return Collections.unmodifiableList(list);
    }
}
