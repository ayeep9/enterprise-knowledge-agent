package com.rag.agent.service.tool;

import com.rag.agent.config.ToolProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.function.Supplier;

/**
 * ============================================================================
 * 工具外部调用防护器 ResilientExecutor（P2 项6）
 * ----------------------------------------------------------------------------
 * 统一收敛：超时（由各 WebClient.block(Duration) 用 rag.tool.timeout-seconds 控制）
 *   + 瞬态错误重试（仅只读/幂等工具）。
 *
 * 纪律：
 *   - readOnly=true（天气查询、Embedding 向量化、Milvus 检索等纯读/纯计算）：
 *     瞬态失败最多尝试 retryMaxAttempts 次，固定间隔退避；
 *   - readOnly=false（删除/写类高危工具，如 delete_doc）：绝不重试！
 *     删除是副作用操作，重试可能导致重复删除/部分失败，一次失败即向上抛错。
 *
 * 演示代码（Demo）：所有 RuntimeException 一律视为可重试（只读天然幂等）；
 * 生产推荐写法（Prod）：
 *   - 用 Resilience4j Retry 精确识别「可重试异常」（IOException/TimeoutException/5xx），
 *     排除 4xx/参数错误；退避改指数 + 抖动；并加熔断器（失败率过高快速失败）。
 */
@Slf4j
@Component
public class ResilientExecutor {

    /** 防护参数 */
    private final ToolProperties props;

    /**
     * Spring 构造注入。
     *
     * @param props 工具防护参数
     */
    public ResilientExecutor(ToolProperties props) {
        this.props = props;
    }

    /**
     * 带重试地执行一次外部调用。
     *
     * @param toolName  工具名（日志用）
     * @param readOnly  true=只读/幂等（允许重试）；false=写/删（绝不重试）
     * @param action    实际调用
     * @param <T>       返回类型
     * @return 调用结果
     */
    public <T> T execute(String toolName, boolean readOnly, Supplier<T> action) {
        // 删除类工具：只跑一次，失败原样抛出（注释：删除绝不重试，避免重复副作用）
        int maxAttempts = readOnly ? Math.max(1, props.getRetryMaxAttempts()) : 1;
        RuntimeException last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                T r = action.get();
                if (attempt > 1) {
                    log.info("[ResilientExecutor] {} 第{}次尝试成功", toolName, attempt);
                }
                return r;
            } catch (RuntimeException e) {
                last = e;
                if (attempt == maxAttempts) {
                    break;
                }
                // 演示：只读工具任何运行时异常都退避重试；生产应甄别瞬态 vs 永久错误
                log.warn("[ResilientExecutor] {} 第{}/{}次失败，{}ms 后重试: {}",
                        toolName, attempt, maxAttempts, props.getRetryBackoffMs(), e.getMessage());
                sleep(props.getRetryBackoffMs());
            }
        }
        throw last;
    }

    /**
     * 退避睡眠（被中断则提前结束，不再重试）。
     *
     * @param ms 睡眠毫秒
     */
    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}
