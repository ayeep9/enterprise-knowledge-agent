package com.rag.agent.service.obs;

import com.rag.agent.config.ObsProperties;
import com.rag.agent.service.llm.Usage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.concurrent.atomic.AtomicLong;

/**
 * ============================================================================
 * 指标聚合服务 MetricsService（P3：内存聚合 + 契约 §6 指标快照）
 * ----------------------------------------------------------------------------
 * 每轮问答记录：输入问题计数 / 总耗时 / prompt/completion token / 工具调用次数 /
 *   坏例次数；GET /api/observability/metrics 返回：
 *   { totalRequests, avgLatencyMs, totalPromptTokens, totalCompletionTokens,
 *     toolCallCount, badCaseCount }（字段逐字对齐契约 §6）。
 *
 * 演示代码（Demo）：全部指标在 JVM 内存用 AtomicLong 聚合，重启即清零；
 * 生产推荐写法（Prod）：
 *   - 指标写 Redis（metrics:* key，契约 §6）并按分钟窗口滚动，或接 Micrometer
 *     → Prometheus 暴露 /actuator/prometheus；
 *   - avgLatencyMs 改 P95/P99 直方图，均值对长尾不敏感。
 */
@Slf4j
@Service
public class MetricsService {

    /** 参数开关 */
    private final ObsProperties props;

    /** 总请求数 */
    private final AtomicLong totalRequests = new AtomicLong();

    /** 累计耗时（毫秒） */
    private final AtomicLong totalLatencyMs = new AtomicLong();

    /** 累计 prompt token */
    private final AtomicLong totalPromptTokens = new AtomicLong();

    /** 累计 completion token */
    private final AtomicLong totalCompletionTokens = new AtomicLong();

    /** 工具调用次数 */
    private final AtomicLong toolCallCount = new AtomicLong();

    /** 坏例次数 */
    private final AtomicLong badCaseCount = new AtomicLong();

    /**
     * Spring 构造注入。
     *
     * @param props 可观测参数
     */
    public MetricsService(ObsProperties props) {
        this.props = props;
    }

    /**
     * 记录一轮问答（请求数 + 耗时 + token 用量）。
     *
     * @param latencyMs 本轮耗时
     * @param usage     本轮 LLM token 合计用量
     */
    public void recordRequest(long latencyMs, Usage usage) {
        if (!props.isEnabled()) {
            return;
        }
        totalRequests.incrementAndGet();
        totalLatencyMs.addAndGet(Math.max(0, latencyMs));
        if (usage != null) {
            totalPromptTokens.addAndGet(Math.max(0, usage.promptTokens()));
            totalCompletionTokens.addAndGet(Math.max(0, usage.completionTokens()));
        }
    }

    /**
     * 记录一次工具调用（rag.agent 链路每次工具执行都计数）。
     */
    public void recordToolCall() {
        if (props.isEnabled()) {
            toolCallCount.incrementAndGet();
        }
    }

    /**
     * 记录一个坏例（BadCaseService 落库时同步计数）。
     */
    public void recordBadCase() {
        if (props.isEnabled()) {
            badCaseCount.incrementAndGet();
        }
    }

    /**
     * 输出契约 §6 指标快照。
     *
     * @return 快照（avgLatencyMs 保留 1 位小数；无请求时为 0）
     */
    public MetricsSnapshot snapshot() {
        long req = totalRequests.get();
        double avg = req == 0 ? 0.0 : Math.round(totalLatencyMs.get() * 10.0 / req) / 10.0;
        return new MetricsSnapshot(
                req,
                avg,
                totalPromptTokens.get(),
                totalCompletionTokens.get(),
                toolCallCount.get(),
                badCaseCount.get());
    }

    /**
     * 指标快照（契约 §6 GET /api/observability/metrics data 结构）。
     *
     * @param totalRequests        累计问答轮次
     * @param avgLatencyMs          平均耗时（毫秒）
     * @param totalPromptTokens    累计 prompt token
     * @param totalCompletionTokens 累计 completion token
     * @param toolCallCount         累计工具调用次数
     * @param badCaseCount          累计坏例数
     */
    public record MetricsSnapshot(long totalRequests, double avgLatencyMs,
                                  long totalPromptTokens, long totalCompletionTokens,
                                  long toolCallCount, long badCaseCount) {
    }
}
