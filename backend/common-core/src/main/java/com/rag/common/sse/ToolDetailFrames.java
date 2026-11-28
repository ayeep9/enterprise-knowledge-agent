package com.rag.common.sse;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * P30 工具明细帧组装（tool_detail）
 * ----------------------------------------------------------------------------
 * 从 ReAct 的 step 轨迹里配对 TOOL_CALL / TOOL_RESULT，生成一条明细帧：
 *   { tool, args, result, latencyMs }
 * 入参/出参只保留摘要（单行、限长），避免长文档或大 JSON 撑爆 SSE 帧。
 * 帧的发送由调用方按开关控制；本类只做纯组装，便于单测。
 * ============================================================================
 */
public final class ToolDetailFrames {

    /** SSE 事件名。 */
    public static final String EVENT_NAME = "tool_detail";

    /** 摘要最大长度。 */
    private static final int MAX_SUMMARY = 300;

    private ToolDetailFrames() {
    }

    /**
     * 消费一个 step，必要时产出明细帧。
     *
     * @param type    step 类型（TOOL_CALL/TOOL_RESULT 等）
     * @param detail  step 明细
     * @param pending 跨 step 的配对状态（同一工具按顺序配对）
     * @return 明细帧；非工具结果或字段缺失时返回 null
     */
    public static Map<String, Object> frame(String type, Map<String, Object> detail,
                                            Map<String, Map<String, Object>> pending) {
        if (type == null || detail == null) {
            return null;
        }
        Object toolName = detail.get("tool");
        if (toolName == null) {
            return null;
        }
        String tool = String.valueOf(toolName);
        if ("TOOL_CALL".equalsIgnoreCase(type)) {
            Map<String, Object> slot = new LinkedHashMap<>();
            slot.put("args", summarize(detail.get("input")));
            slot.put("start", System.currentTimeMillis());
            pending.put(tool, slot);
            return null;
        }
        if (!"TOOL_RESULT".equalsIgnoreCase(type)) {
            return null;
        }
        Map<String, Object> slot = pending.remove(tool);
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("tool", tool);
        frame.put("args", slot == null ? "" : String.valueOf(slot.get("args")));
        frame.put("result", summarize(detail.get("outputSummary")));
        long latency = number(detail.get("latencyMs"));
        if (latency < 0 && slot != null) {
            latency = System.currentTimeMillis() - number(slot.get("start"));
        }
        frame.put("latencyMs", Math.max(0L, latency));
        return frame;
    }

    /**
     * 文本摘要：压缩空白并限长。
     *
     * @param raw 原始值
     * @return 摘要
     */
    public static String summarize(Object raw) {
        if (raw == null) {
            return "";
        }
        String text = String.valueOf(raw).replaceAll("\\s+", " ").trim();
        return text.length() <= MAX_SUMMARY ? text : text.substring(0, MAX_SUMMARY) + "…";
    }

    private static long number(Object value) {
        return value instanceof Number n ? n.longValue() : -1L;
    }
}
