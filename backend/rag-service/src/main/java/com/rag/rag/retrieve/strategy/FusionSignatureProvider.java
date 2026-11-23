package com.rag.rag.retrieve.strategy;

/**
 * ============================================================================
 * 融合策略签名提供者 FusionSignatureProvider（P21，缓存隔离用）
 * ----------------------------------------------------------------------------
 * 由 rag-service 的 {@code RetrievalFusionStrategyFactory} 实现；rag-kb 的
 * {@code RetrievalCacheKeyGenerator} 只依赖本接口（不反向依赖策略实现），
 * 从而保持「缓存模块 ← 策略模块」单向依赖，且单测可用固定签名桩注入。
 *
 * 约束：实现必须**快速、无副作用、允许任意线程调用**（缓存 key 生成在检索主链路上）。
 * ============================================================================
 */
public interface FusionSignatureProvider {

    /**
     * 当前生效的融合策略签名（含策略名/权重/RRF k/归一化开关/灰度列表）。
     *
     * @return 短签名；不可用时返回 "base"（表示缓存不区分策略）
     */
    String strategySignature();

    /**
     * 当前生效的策略名（用于状态接口与日志）。
     *
     * @return 策略名，未知配置原样返回
     */
    String strategyName();
}
