package com.rag.kb.feedback.model;

import com.rag.rag.retrieve.HybridChunk;

import java.time.LocalDateTime;
import java.util.List;

/**
 * ============================================================================
 * 用户反馈值对象 UserFeedback（P24，交付物 2）
 * ----------------------------------------------------------------------------
 * 一次反馈 = 单轮问答结果的快照引用：
 *   sessionId / messageId / kbId / query / 召回分片 / traceId +
 *   expId / version / strategySig / experimentSig / cacheStatus（可追溯检索上下文）。
 *
 * 不可变记录，提交线程构建后交给异步队列；回流时原样落 rag_retrieval_sample
 * （source=USER_FEEDBACK），因此与 P23 自动采样样本完全同构。
 * ============================================================================
 *
 * @param sessionId     P13 会话 ID（归属校验用，落库转字符串）
 * @param messageId     单轮消息 ID（前端生成或 AI 消息 seq）
 * @param kbId          知识库空间
 * @param query         用户问句
 * @param type          反馈类型
 * @param remark        文本备注（可空，截断 max-remark-length）
 * @param traceId       链路 ID（可空，服务端补齐）
 * @param expId         实验 ID（可空，默认 baseline）
 * @param version       实验版本（可空，默认 baseline）
 * @param strategySig   融合策略签名（P21）
 * @param experimentSig 实验签名（P22）
 * @param cacheStatus   缓存状态（HIT_L1/HIT_L2/MISS/BYPASS/FEEDBACK）
 * @param latencyMs     原始检索耗时（可空）
 * @param chunks        召回分片（可空；为空时仍回流，仅样本 payload 为空）
 * @param submittedBy   提交人
 * @param submittedAt   提交时间
 */
public record UserFeedback(Long sessionId, String messageId, String kbId, String query,
                           FeedbackTypeEnum type, String remark, String traceId,
                           String expId, String version, String strategySig, String experimentSig,
                           String cacheStatus, Integer latencyMs, List<HybridChunk> chunks,
                           String submittedBy, LocalDateTime submittedAt) {

    /** 是否负向反馈。 */
    public boolean negative() {
        return type != null && type.negative();
    }
}
