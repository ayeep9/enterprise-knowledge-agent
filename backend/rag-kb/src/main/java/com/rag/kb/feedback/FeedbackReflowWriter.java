package com.rag.kb.feedback;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.kb.entity.RetrievalSampleEntity;
import com.rag.kb.evaluation.sample.RetrievalSamplePayload;
import com.rag.kb.evaluation.sample.SamplePayloadBuilder;
import com.rag.kb.feedback.audit.FeedbackAuditSink;
import com.rag.kb.feedback.config.FeedbackProperties;
import com.rag.kb.feedback.model.UserFeedback;
import com.rag.kb.repository.RetrievalSampleRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * ============================================================================
 * 反馈回流写端 FeedbackReflowWriter（P24，交付物 4 / 门禁③）
 * ----------------------------------------------------------------------------
 * 把一条负向反馈写成一条 P23 样本（rag_retrieval_sample）：
 *   source=USER_FEEDBACK（与自动采样 AUTO_SAMPLE 区分）
 *   feedback_type / session_id / message_id / operator 完整留痕
 *   exp_id/version/strategy_sig/experiment_sig/cache_status 可追溯检索上下文
 *   recall_json/fused_json 由 SamplePayloadBuilder 按召回分片重建，可离线复现
 *
 * 写库前二次确认 reflow-enabled（排队期间可能被 Nacos 关闭）→ 返回 0 不落库。
 * ============================================================================
 */
@Slf4j
@Component
public class FeedbackReflowWriter implements FeedbackQueueDispatcher.FeedbackWriter {

    /** 样本来源：用户反馈回流。 */
    public static final String SOURCE_USER_FEEDBACK = "USER_FEEDBACK";

    /** 样本来源：P23 自动采样。 */
    public static final String SOURCE_AUTO_SAMPLE = "AUTO_SAMPLE";

    private final ObjectProvider<FeedbackProperties> propertiesProvider;

    private final RetrievalSampleRepository sampleRepository;

    private final SamplePayloadBuilder payloadBuilder;

    private final FeedbackMetrics metrics;

    private final ObjectProvider<FeedbackAuditSink> auditProvider;

    /**
     * 构造。
     *
     * @param propertiesProvider 配置
     * @param sampleRepository   样本仓库
     * @param objectMapper       JSON 序列化
     * @param metrics            指标
     * @param auditProvider      审计
     */
    public FeedbackReflowWriter(ObjectProvider<FeedbackProperties> propertiesProvider,
                                RetrievalSampleRepository sampleRepository,
                                ObjectProvider<ObjectMapper> objectMapper,
                                FeedbackMetrics metrics,
                                ObjectProvider<FeedbackAuditSink> auditProvider) {
        this.propertiesProvider = propertiesProvider;
        this.sampleRepository = sampleRepository;
        this.payloadBuilder = new SamplePayloadBuilder(objectMapper == null ? null : objectMapper.getIfAvailable());
        this.metrics = metrics;
        this.auditProvider = auditProvider;
    }

    @Override
    public long write(UserFeedback feedback) {
        FeedbackProperties props = props();
        if (!props.isReflowEnabled()) {
            log.info("[Feedback] 回流开关已关闭，跳过落库 kb={} session={}",
                    feedback.kbId(), feedback.sessionId());
            return 0L;
        }
        if (feedback.kbId() != null) {
            int limit = props.effectiveDailyLimit();
            if (limit > 0) {
                long today = sampleRepository.countByKbIdAndSourceAndCreatedAtGreaterThanEqual(
                        feedback.kbId(), SOURCE_USER_FEEDBACK, LocalDate.now().atStartOfDay());
                if (today >= limit) {
                    log.warn("[Feedback] 单空间日回流上限已达（{}/{}），不再新增回流样本 kb={} query={}",
                            today, limit, feedback.kbId(), abbreviate(feedback.query()));
                    return 0L;
                }
            }
        }
        String expId = blankTo(feedback.expId(), "baseline");
        String version = blankTo(feedback.version(), "baseline");
        String cacheStatus = blankTo(feedback.cacheStatus(), "FEEDBACK");
        String traceId = blankTo(feedback.traceId(), "feedback-" + System.currentTimeMillis());
        int latency = feedback.latencyMs() == null ? 0 : Math.max(0, feedback.latencyMs());
        RetrievalSamplePayload payload = payloadBuilder.build(feedback.kbId(), expId, version,
                feedback.query(), feedback.strategySig(), feedback.experimentSig(), cacheStatus,
                traceId, latency, feedback.chunks(), props.effectiveTopChunks());

        RetrievalSampleEntity entity = new RetrievalSampleEntity();
        entity.setKbId(feedback.kbId());
        entity.setExpId(expId);
        entity.setVersion(version);
        entity.setQueryText(payload.query());
        entity.setStrategySig(feedback.strategySig());
        entity.setExperimentSig(feedback.experimentSig());
        entity.setCacheStatus(cacheStatus);
        entity.setTraceId(traceId);
        entity.setLatencyMs(latency);
        entity.setHitCount(payload.hitCount());
        entity.setRecallJson(payload.recallJson());
        entity.setFusedJson(payload.fusedJson());
        entity.setSource(SOURCE_USER_FEEDBACK);
        entity.setFeedbackType(feedback.type() == null ? null : feedback.type().name());
        entity.setSessionId(feedback.sessionId() == null ? null : String.valueOf(feedback.sessionId()));
        entity.setMessageId(feedback.messageId());
        entity.setOperator(feedback.submittedBy());
        entity.setCreatedAt(LocalDateTime.ofInstant(
                java.time.Instant.ofEpochMilli(payload.sampledAt()), ZoneId.systemDefault()));
        RetrievalSampleEntity saved = sampleRepository.save(entity);

        if (metrics != null) {
            metrics.onReflow();
        }
        audit().onEvent("FEEDBACK_REFLOED", feedback.submittedBy(), feedback.kbId(),
                feedback.sessionId(), feedback.messageId(), traceId,
                "sampleId=" + saved.getSampleId() + ",type=" + feedback.type()
                        + ",chunks=" + payload.hitCount());
        log.info("[Feedback] 回流样本入库 sampleId={} kb={} type={} session={} message={} hit={}",
                saved.getSampleId(), feedback.kbId(), feedback.type(), feedback.sessionId(),
                feedback.messageId(), payload.hitCount());
        return saved.getSampleId() == null ? 0L : saved.getSampleId();
    }

    private FeedbackProperties props() {
        return propertiesProvider == null ? new FeedbackProperties()
                : propertiesProvider.getIfAvailable(FeedbackProperties::new);
    }

    private FeedbackAuditSink audit() {
        FeedbackAuditSink sink = auditProvider == null ? null : auditProvider.getIfAvailable();
        return sink == null ? (event, operator, kbId, sessionId, messageId, traceId, detail) -> {
        } : sink;
    }

    private static String abbreviate(String query) {
        if (query == null) {
            return "";
        }
        return query.length() <= 40 ? query : query.substring(0, 40) + "...";
    }

    private static String blankTo(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }
}
