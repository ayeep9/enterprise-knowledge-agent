package com.rag.bridge.langchain4j.health;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * P14 模型健康探针结果 ModelProbeResult
 * ----------------------------------------------------------------------------
 * 固定字段契约（code/category/type/message/retryable/alertLevel 与 AiErrorCodeEnum 一致），
 * 供容器就绪探针、监控面板、运维脚本直接消费：
 *   - status=up        → code=0；
 *   - status=down      → code 取自 AiErrorCodeEnum（6101 超时 / 6102 鉴权 / 6103 路径 / 6104 限流 / 6105 不可用 ...）；
 *   - status=disabled  → code=6202（仅表示探针关闭，不是故障）。
 * ============================================================================
 *
 * @param enabled       探针是否启用
 * @param up            底层模型是否可用
 * @param status        up / down / disabled
 * @param code          统一异常码（up 时为 0）
 * @param type          稳定机器名
 * @param category      大类
 * @param message       面向运维的说明（不含堆栈）
 * @param retryable     是否建议重试
 * @param alertLevel    告警级别
 * @param latencyMs     本次探测耗时
 * @param timeoutMs     本次生效超时
 * @param model         模型名
 * @param baseUrl       原始 baseUrl
 * @param resolvedBaseUrl 归一后的 baseUrl
 * @param completionsPath 生效的 completionsPath
 * @param finalUrl      最终请求地址（诊断路径拼接）
 * @param probedAt      探测时间（ISO-8601）
 * @param totalProbes   累计探测次数
 * @param upProbes      累计成功次数
 * @param downProbes    累计失败次数
 * @param lastError     最近一次失败摘要（成功时为 null）
 */
public record ModelProbeResult(boolean enabled,
                               boolean up,
                               String status,
                               int code,
                               String type,
                               String category,
                               String message,
                               boolean retryable,
                               String alertLevel,
                               long latencyMs,
                               long timeoutMs,
                               String model,
                               String baseUrl,
                               String resolvedBaseUrl,
                               String completionsPath,
                               String finalUrl,
                               String probedAt,
                               long totalProbes,
                               long upProbes,
                               long downProbes,
                               String lastError) {

    /** 结构化视图（Controller 返回体 / 运维脚本）。 */
    public Map<String, Object> toView() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("enabled", enabled);
        view.put("up", up);
        view.put("status", status);
        view.put("code", code);
        view.put("type", type);
        view.put("category", category);
        view.put("message", message);
        view.put("retryable", retryable);
        view.put("alertLevel", alertLevel);
        view.put("latencyMs", latencyMs);
        view.put("timeoutMs", timeoutMs);
        view.put("model", model);
        view.put("baseUrl", baseUrl);
        view.put("resolvedBaseUrl", resolvedBaseUrl);
        view.put("completionsPath", completionsPath);
        view.put("finalUrl", finalUrl);
        view.put("probedAt", probedAt);
        Map<String, Object> counters = new LinkedHashMap<>();
        counters.put("total", totalProbes);
        counters.put("up", upProbes);
        counters.put("down", downProbes);
        view.put("counters", counters);
        view.put("lastError", lastError);
        return view;
    }
}
