package com.rag.rag.retrieve.strategy;

import com.rag.rag.retrieve.HybridChunk;

import java.util.List;

/**
 * ============================================================================
 * 融合执行结果 FusionOutcome（P21）
 * ----------------------------------------------------------------------------
 * 除分片列表外，显式带回「实际生效策略名」与「是否发生降级」：
 *   - HybridRetriever 用 strategyName() 打检索日志（门禁①要求日志打印对应策略）；
 *   - 降级时 strategyName() 为 "rrf(降级:<请求策略>)"，异常不外抛（门禁⑥链路不中断）；
 *   - degraded 供 metrics 打标，便于告警「策略配置错误/策略实现抛错」。
 * ============================================================================
 *
 * @param chunks       融合后分片（已回填正文的 HybridChunk，按融合得分降序）
 * @param strategyName 实际生效策略名（含降级标记，用于日志/接口展示）
 * @param degraded     是否发生降级（未知策略/灰度禁用/策略抛异常）
 * @param signature    本次使用的参数签名（写入缓存 key 的同一值，便于排障对照）
 */
public record FusionOutcome(List<HybridChunk> chunks, String strategyName, boolean degraded,
                            String signature) {
}
