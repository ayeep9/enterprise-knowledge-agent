package com.rag.kb.pipeline;

import com.rag.kb.config.ImportProperties;

/**
 * ============================================================================
 * 导入重试策略 ImportRetryPolicy（P17）
 * ----------------------------------------------------------------------------
 * 退避：retry-backoff-ms × 2^(attempt-1)，封顶 max-backoff-ms（默认 3s/6s/12s…）。
 * 次数：max-retry 为「总尝试次数」（默认 3 = 首次 + 2 次重试）。
 * ============================================================================
 */
public class ImportRetryPolicy {

    private final ImportProperties props;

    /**
     * 构造。
     *
     * @param props 导入配置
     */
    public ImportRetryPolicy(ImportProperties props) {
        this.props = props;
    }

    /**
     * 第 attempt 次尝试失败后、排下一次重试前的等待时间。
     *
     * @param attempt 下一次尝试序号（1 起）
     * @return 毫秒
     */
    public long backoffMillis(int attempt) {
        long base = Math.max(1L, props.getRetryBackoffMs());
        int shift = Math.max(0, Math.min(attempt - 1, 20));
        long value = base << shift;
        long cap = Math.max(base, props.getMaxBackoffMs());
        return Math.min(value, cap);
    }

    /**
     * 是否还能再试一次。
     *
     * @param attempt 当前尝试序号（0 起）
     * @return true=可排重试
     */
    public boolean canRetry(int attempt) {
        return attempt + 1 < props.effectiveMaxRetry();
    }
}
