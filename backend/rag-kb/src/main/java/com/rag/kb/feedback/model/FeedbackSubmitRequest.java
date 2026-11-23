package com.rag.kb.feedback.model;

import com.rag.rag.retrieve.HybridChunk;

import java.util.List;

/**
 * ============================================================================
 * 反馈提交请求 FeedbackSubmitRequest（P24）
 * ----------------------------------------------------------------------------
 * 前端在单轮问答结果上提交：类型（字符串，服务端转枚举做友好校验）+ 备注 +
 * 绑定上下文（sessionId/messageId/kbId/query/召回分片/traceId/实验与策略签名）。
 * 类型非法不抛 400，交由服务层统一返回 FEEDBACK_INVALID(2019)。
 * ============================================================================
 *
 * @param sessionId     会话 ID（P13 持久化会话为数字；内存会话可空）
 * @param messageId     消息 ID（前端生成的单轮标识）
 * @param kbId          知识库空间
 * @param query         本轮问句
 * @param feedbackType  THUMB_UP/IRRELEVANT/HALLUCINATION/INCOMPLETE/DOC_ERROR
 * @param remark        备注（可空，超长截断）
 * @param traceId       链路 traceId（可空，服务端补）
 * @param expId         实验 ID（可空）
 * @param version       实验版本（可空）
 * @param strategySig   融合策略签名（可空）
 * @param experimentSig 实验签名（可空）
 * @param cacheStatus   缓存状态（可空）
 * @param latencyMs     本轮检索耗时（可空）
 * @param chunks        本轮召回分片（可空/截断）
 */
public record FeedbackSubmitRequest(Long sessionId, String messageId, String kbId, String query,
                                    String feedbackType, String remark, String traceId, String expId,
                                    String version, String strategySig, String experimentSig,
                                    String cacheStatus, Integer latencyMs, List<HybridChunk> chunks) {

    /**
     * 转为服务层反馈对象（提交人由控制器注入）。
     *
     * @return 反馈
     */
    public UserFeedback toFeedback() {
        return new UserFeedback(sessionId, messageId, kbId, query, FeedbackTypeEnum.from(feedbackType),
                remark, traceId, expId, version, strategySig, experimentSig, cacheStatus, latencyMs,
                chunks, null, null);
    }
}
