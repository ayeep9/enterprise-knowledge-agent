package com.rag.rag.retrieve.strategy;

import java.util.List;

/**
 * ============================================================================
 * 检索融合策略 SPI RetrievalFusionStrategy（P21）
 * ----------------------------------------------------------------------------
 * 职责边界（重要）：
 *   - **只做排序**：输入两路召回分片（已按权限可见集过滤后的结果），输出融合得分与顺序；
 *   - **不碰正文**：不读取/不修改 content，正文由 HybridRetriever 按 (docId,chunkIndex) 回填；
 *   - **不查库**：实现必须无副作用、可重复调用（便于单测与缓存），异常由工厂统一兜底。
 *
 * 扩展方式：实现本接口并注册为 Spring Bean（或用 {@code @EnableFusionStrategy} 导入的
 * 配置类声明 @Bean），工厂按 {@link #name()} 自动收录；别名（weighted/linear）由工厂维护。
 * 既有 P8 的 {@code com.rag.rag.retrieve.FusionStrategy} 保持不动（兼容基线 RRF 兜底）。
 * ============================================================================
 */
public interface RetrievalFusionStrategy {

    /**
     * 策略规范名（小写连字符，如 rrf / linear-weight / raw）。
     *
     * @return 策略名，需全局唯一
     */
    String name();

    /**
     * 执行融合排序。
     *
     * @param vectorChunks 向量路召回分片（按原始得分降序）
     * @param bm25Chunks   BM25 路召回分片（按原始得分降序）
     * @param param        本次检索的参数快照
     * @return 融合后的分片列表（按 fusedScore 降序；不得返回 null）
     */
    List<FusedChunk> fusion(List<VectorChunk> vectorChunks, List<Bm25Chunk> bm25Chunks, FusionParam param);
}
