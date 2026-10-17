package com.rag.agent.service.agent;

import com.rag.rag.retrieve.HybridChunk;

import java.util.List;
import java.util.Set;

/**
 * ============================================================================
 * P4-1 检索端口（agent→rag 远程化的切换点）
 * ----------------------------------------------------------------------------
 * local    ：本地进程内 HybridRetriever（聚合部署，无 RPC）。
 * openfeign：经 Nacos 发现 rag-rag，调 /internal/retrieve 远程检索（独立进程部署）。
 * 业务语义完全一致——RagSubAgent 不感知下方是本地 Bean 还是 HTTP。
 */
public interface RetrievePort {

    /**
     * 混合检索。
     *
     * @param query         用户问题
     * @param visibleDocIds 可见 doc_id 集合
     * @return 命中片段（含正文 content）
     */
    List<HybridChunk> retrieve(String query, Set<Long> visibleDocIds);
}
