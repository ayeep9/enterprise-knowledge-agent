package com.rag.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * 工具执行防护参数 ToolProperties（rag.tool.*，P2 项6）
 * ----------------------------------------------------------------------------
 * 统一外部调用超时与只读重试策略，散落在各工具/WebClient 里的硬编码超时收敛于此。
 *
 * 生产推荐写法（Prod）：
 *   - 引入 Resilience4j（熔断 Bulkhead/Retry/TimeLimiter）做分级熔断；
 *   - 退避改指数退避 + 抖动（exponential backoff with jitter），避免重试风暴。
 */
@Data
@ConfigurationProperties(prefix = "rag.tool")
public class ToolProperties {

    /** 外部 HTTP/向量调用默认超时（秒） */
    private int timeoutSeconds = 15;

    /** 只读工具瞬态错误最大尝试次数（含首次）：2 = 失败后重试 1 次 */
    private int retryMaxAttempts = 2;

    /** 重试退避固定间隔（毫秒） */
    private long retryBackoffMs = 300;
}
