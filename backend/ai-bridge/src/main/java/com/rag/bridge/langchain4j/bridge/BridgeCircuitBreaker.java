package com.rag.bridge.langchain4j.bridge;

import com.rag.bridge.langchain4j.config.BridgeProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ============================================================================
 * P10 桥接层熔断器（轻量、无第三方依赖、无独立线程池）
 * ----------------------------------------------------------------------------
 * 状态机：
 *   CLOSED   —— 正常调用；
 *   OPEN     —— 连续失败达阈值，冷却期内直接走原生 Spring AI 生成（不再尝试桥接增强）；
 *   HALF-OPEN—— 冷却结束，放行一次真实调用；成功则 CLOSED，失败则重新计时 OPEN。
 *
 * 只做计数与时间判定（当前时间来自 System.currentTimeMillis），不起线程、不阻塞调用方。
 * ============================================================================
 */
public class BridgeCircuitBreaker {

    private static final Logger log = LoggerFactory.getLogger(BridgeCircuitBreaker.class);

    private final BridgeProperties properties;
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private final AtomicBoolean open = new AtomicBoolean(false);

    private volatile long openedAtMillis;

    public BridgeCircuitBreaker(BridgeProperties properties) {
        this.properties = properties;
    }

    /** 是否处于打开状态（冷却结束后返回 false，即放行半开试探）。 */
    public boolean isOpen() {
        if (!open.get()) {
            return false;
        }
        long cooldownMillis = Math.max(1, properties.getFallback().getCooldownSeconds()) * 1000L;
        if (System.currentTimeMillis() - openedAtMillis >= cooldownMillis) {
            log.info("[BridgeCircuit] 冷却结束，进入半开试探（失败阈值={}）",
                    properties.getFallback().getFailureThreshold());
            return false;
        }
        return true;
    }

    /** 记录一次成功：清零计数并关闭熔断。 */
    public void recordSuccess() {
        int previous = consecutiveFailures.getAndSet(0);
        if (open.getAndSet(false)) {
            log.info("[BridgeCircuit] 熔断恢复为 CLOSED（此前连续失败 {} 次）", previous);
        }
    }

    /** 记录一次失败：达阈值打开熔断。 */
    public void recordFailure(Throwable error) {
        int failures = consecutiveFailures.incrementAndGet();
        int threshold = Math.max(1, properties.getFallback().getFailureThreshold());
        if (failures >= threshold && !open.getAndSet(true)) {
            openedAtMillis = System.currentTimeMillis();
            log.warn("[BridgeCircuit] 熔断打开为 OPEN：连续失败 {} 次（阈值 {}），冷却 {}s；期间直接走原生 Spring AI 生成 cause={}",
                    failures, threshold, properties.getFallback().getCooldownSeconds(),
                    error == null ? "n/a" : error.toString());
        }
    }

    /** 当前连续失败次数（运维/单测观测用）。 */
    public int consecutiveFailures() {
        return consecutiveFailures.get();
    }

    /** 是否熔断打开（不触发半开判定，观测用）。 */
    public boolean isOpenRaw() {
        return open.get();
    }

    /** 手动复位（运维脚本/单测用）。 */
    public void reset() {
        consecutiveFailures.set(0);
        if (open.getAndSet(false)) {
            log.info("[BridgeCircuit] 手动复位为 CLOSED");
        }
    }
}
