package com.rag.kb.retrieval.cache.event;

/**
 * ============================================================================
 * 检索缓存失效事件 RetrievalCacheInvalidEvent（P20）
 * ----------------------------------------------------------------------------
 * 为什么用事件而不是直接调用：失效来源分散在 P17 导入、P18 回收站/快照、
 * P19 空间管理三处，且「写成功」与「缓存失效」必须解耦——
 * 缓存不可用不得回滚业务、也不得阻塞主链路（硬约束 5：MQ 异步失效）。
 *
 * 两种粒度（docId&lt;=0 表示整空间）：
 *   - 文档级：导入成功 / 覆盖上传 / 快照回滚 / 移入回收站 / 硬删；
 *   - 空间级：空间停用 / 配额变更 / 手动清空单空间缓存。
 * ============================================================================
 *
 * @param scope     知识库空间 ID
 * @param docId     文档 ID（&lt;=0 表示空间级失效）
 * @param reason    触发原因（SUCCESS/OVERWRITE/ROLLBACK/RECYCLED/PURGED/SPACE_DISABLED/MANUAL…）
 * @param source    触发来源（import/recycle/space/manual）
 * @param timestamp 事件时间戳（ms）
 */
public record RetrievalCacheInvalidEvent(String scope, long docId, String reason, String source, long timestamp) {

    /**
     * 文档级失效事件。
     *
     * @param scope  空间 ID
     * @param docId  文档 ID
     * @param reason 原因
     * @param source 来源
     * @return 事件
     */
    public static RetrievalCacheInvalidEvent doc(String scope, long docId, String reason, String source) {
        return new RetrievalCacheInvalidEvent(scope, docId, reason, source, System.currentTimeMillis());
    }

    /**
     * 空间级失效事件。
     *
     * @param scope  空间 ID
     * @param reason 原因
     * @param source 来源
     * @return 事件
     */
    public static RetrievalCacheInvalidEvent space(String scope, String reason, String source) {
        return new RetrievalCacheInvalidEvent(scope, -1L, reason, source, System.currentTimeMillis());
    }

    /**
     * 是否空间级。
     *
     * @return true=空间级
     */
    public boolean scopeWide() {
        return docId <= 0L;
    }
}
