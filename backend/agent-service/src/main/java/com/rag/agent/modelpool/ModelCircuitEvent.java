package com.rag.agent.modelpool;

/**
 * ============================================================================
 * 熔断状态事件 ModelCircuitEvent（P28：审计 + P25 告警工单联动）
 * ----------------------------------------------------------------------------
 * 由 {@link ModelCircuitBreaker} 在状态迁移（CLOSED→OPEN / OPEN→HALF_OPEN /
 * HALF_OPEN→CLOSED）时发布；gateway 侧监听后写审计并生成告警工单。
 * ============================================================================
 *
 * @param engine   引擎名
 * @param modelId  模型 id
 * @param state    迁移后的状态（OPEN / HALF_OPEN / CLOSED）
 * @param reason   触发原因（失败率/连续失败/恢复）
 * @param traceId  链路 id（可空）
 * @param timestamp 事件时间戳（毫秒）
 */
public record ModelCircuitEvent(String engine, String modelId, String state,
                                String reason, String traceId, long timestamp) {
}
