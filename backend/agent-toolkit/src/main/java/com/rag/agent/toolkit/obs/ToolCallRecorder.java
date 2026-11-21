package com.rag.agent.toolkit.obs;

import com.rag.common.obs.TokenUsageRecorder;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 工具调用埋点收集器 ToolCallRecorder（P11）
 * ----------------------------------------------------------------------------
 *   - 内存环形缓冲（默认 200 条）：供 /internal/tool-agent/status 观察最近调用；
 *   - 持久化：若容器内存在 {@link TokenUsageRecorder}（P10 留痕 → tool_records 表），
 *     则以「已脱敏的摘要」入库，保证敏感参数不落库、不落日志；
 *   - 全链路可观测：开始/结束日志由切面输出，本类只负责留存与汇总。
 * ============================================================================
 */
public class ToolCallRecorder {

    /** 环形缓冲容量。 */
    static final int CAPACITY = 200;

    private final Deque<ToolCallRecord> ring = new ArrayDeque<>();

    private final ObjectProvider<TokenUsageRecorder> tokenUsageRecorder;

    /**
     * 构造收集器。
     *
     * @param tokenUsageRecorder P10 留痕器（可空）
     */
    public ToolCallRecorder(ObjectProvider<TokenUsageRecorder> tokenUsageRecorder) {
        this.tokenUsageRecorder = tokenUsageRecorder;
    }

    /**
     * 记录一次调用。
     *
     * @param record 埋点
     */
    public void record(ToolCallRecord record) {
        if (record == null) {
            return;
        }
        synchronized (ring) {
            ring.addLast(record);
            while (ring.size() > CAPACITY) {
                ring.pollFirst();
            }
        }
        TokenUsageRecorder usage = tokenUsageRecorder == null ? null : tokenUsageRecorder.getIfAvailable();
        if (usage != null) {
            usage.record(record.traceId(), record.sessionId(), record.tool(),
                    record.inputSummary(), record.outputSummary(), record.latencyMs());
        }
    }

    /**
     * 最近 N 条（时间正序）。
     *
     * @param limit 条数
     * @return 记录
     */
    public List<ToolCallRecord> recent(int limit) {
        List<ToolCallRecord> all;
        synchronized (ring) {
            all = new ArrayList<>(ring);
        }
        int n = Math.max(0, Math.min(limit, all.size()));
        return new ArrayList<>(all.subList(all.size() - n, all.size()));
    }

    /**
     * 最近 N 条的可序列化视图。
     *
     * @param limit 条数
     * @return Map 列表
     */
    public List<Map<String, Object>> snapshot(int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ToolCallRecord r : recent(limit)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("traceId", r.traceId());
            m.put("sessionId", r.sessionId());
            m.put("tool", r.tool());
            m.put("user", r.user());
            m.put("ok", r.ok());
            m.put("errorType", r.errorType());
            m.put("errorMessage", r.errorMessage());
            m.put("input", r.inputSummary());
            m.put("output", r.outputSummary());
            m.put("latencyMs", r.latencyMs());
            m.put("at", r.timestamp());
            out.add(m);
        }
        return out;
    }

    /** 清空内存缓冲（测试）。 */
    public void clear() {
        synchronized (ring) {
            ring.clear();
        }
    }
}
