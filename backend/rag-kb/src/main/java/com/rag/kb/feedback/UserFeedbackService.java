package com.rag.kb.feedback;

import com.rag.common.ErrorCode;
import com.rag.common.context.UserContext;
import com.rag.common.BizException;
import com.rag.kb.entity.RetrievalSampleEntity;
import com.rag.kb.feedback.audit.FeedbackAuditSink;
import com.rag.kb.feedback.config.FeedbackProperties;
import com.rag.kb.feedback.model.FeedbackTypeEnum;
import com.rag.kb.feedback.model.UserFeedback;
import com.rag.kb.pipeline.KbAccessDeniedException;
import com.rag.kb.repository.RetrievalSampleRepository;
import com.rag.kb.space.rbac.KbRbacService;
import com.rag.kb.space.rbac.KbRole;
import jakarta.persistence.criteria.Predicate;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * ============================================================================
 * 用户反馈服务 UserFeedbackService（P24 交付物 1，门禁①–⑥）
 * ----------------------------------------------------------------------------
 * 提交链路（旁路，零 DB 访问、不阻塞问答）：
 *   参数校验 → RBAC 读权限 → 会话归属校验 → 指标/审计 → 去重判定 → 入队
 *   （日上限/落库/重试全部在 dispatcher 单线程内完成，DB 阻塞不影响接口返回）
 *
 * 回流判定顺序（任一不满足即「仅记录不回流」）：
 *   enabled → reflow-enabled → 负向类型 → editor-reflow-only 角色门 → 去重窗口
 *   → （写端）单空间日上限
 *
 * 查询权限：平台 ADMIN / 空间 ADMIN+ 可看全空间；其他用户必须带本人会话，
 * 且只能看到自己提交的记录。
 * ============================================================================
 */
@Slf4j
@Service
public class UserFeedbackService {

    private final ObjectProvider<FeedbackProperties> propertiesProvider;

    private final FeedbackQueueDispatcher dispatcher;

    private final FeedbackDeduper deduper;

    private final FeedbackMetrics metrics;

    private final ObjectProvider<FeedbackAuditSink> auditProvider;

    private final KbRbacService rbac;

    private final RetrievalSampleRepository sampleRepository;

    private final ObjectProvider<com.rag.agent.toolkit.session.SessionManager> sessionProvider;

    /**
     * 构造。
     *
     * @param propertiesProvider 配置（热生效）
     * @param dispatcher         异步派发
     * @param deduper            去重
     * @param metrics            指标
     * @param auditProvider      审计
     * @param rbac               空间 RBAC
     * @param sampleRepository   评估样本仓库
     * @param sessionProvider    会话管理器（可缺省）
     */
    public UserFeedbackService(ObjectProvider<FeedbackProperties> propertiesProvider,
                               FeedbackQueueDispatcher dispatcher, FeedbackDeduper deduper,
                               FeedbackMetrics metrics, ObjectProvider<FeedbackAuditSink> auditProvider,
                               KbRbacService rbac, RetrievalSampleRepository sampleRepository,
                               ObjectProvider<com.rag.agent.toolkit.session.SessionManager> sessionProvider) {
        this.propertiesProvider = propertiesProvider;
        this.dispatcher = dispatcher;
        this.deduper = deduper;
        this.metrics = metrics;
        this.auditProvider = auditProvider;
        this.rbac = rbac;
        this.sampleRepository = sampleRepository;
        this.sessionProvider = sessionProvider;
    }

    /**
     * 提交反馈（永不因后端异常失败）。
     *
     * @param userId  提交人
     * @param request 反馈请求
     * @return 受理结果
     */
    public Map<String, Object> submit(String userId, UserFeedback request) {
        FeedbackProperties props = props();
        if (!props.isEnabled()) {
            throw new BizException(ErrorCode.FEEDBACK_DISABLED, "反馈功能已关闭（rag.retrieval.feedback.enabled=false）");
        }
        if (request == null || request.kbId() == null || request.kbId().isBlank()) {
            throw new BizException(ErrorCode.FEEDBACK_INVALID, "kbId 不能为空");
        }
        if (request.type() == null) {
            throw new BizException(ErrorCode.FEEDBACK_INVALID, "feedbackType 非法（可选 THUMB_UP/IRRELEVANT/HALLUCINATION/INCOMPLETE/DOC_ERROR）");
        }
        String kbId = request.kbId().trim();
        String query = request.query() == null ? "" : request.query().trim();
        String traceId = blankTo(request.traceId(), "feedback-" + UUID.randomUUID().toString().substring(0, 12));
        String remark = request.remark() == null ? null
                : request.remark().length() > props.effectiveMaxRemarkLength()
                ? request.remark().substring(0, props.effectiveMaxRemarkLength()) : request.remark();

        // 1) 空间读权限（跨空间 → KbAccessDeniedException → 控制器 1003）
        rbac.require(kbId, userId, KbRole.READER, false, "feedback.submit", traceId);
        // 2) 会话归属（存在会话时）
        requireOwnSession(request.sessionId(), userId);

        UserFeedback feedback = new UserFeedback(request.sessionId(), request.messageId(), kbId, query,
                request.type(), remark, traceId, request.expId(), request.version(),
                request.strategySig(), request.experimentSig(), request.cacheStatus(),
                request.latencyMs(), request.chunks(), userId, LocalDateTime.now());

        if (metrics != null) {
            metrics.onSubmit(feedback.type().name(), kbId, blankTo(feedback.expId(), "baseline"));
        }
        audit().onEvent("FEEDBACK_SUBMITTED", userId, kbId, feedback.sessionId(), feedback.messageId(),
                traceId, "type=" + feedback.type() + ",remark=" + (remark == null ? "" : remark)
                        + ",chunks=" + (feedback.chunks() == null ? 0 : feedback.chunks().size()));

        String reason = null;
        if (!props.isReflowEnabled()) {
            reason = "reflow-disabled";
        } else if (!feedback.negative()) {
            reason = "positive";
        } else if (props.isEditorReflowOnly() && !canReflowByRole(kbId, userId)) {
            reason = "role-below-editor";
        } else if (!deduper.accept(kbId, query, System.currentTimeMillis(), props.dedupeWindowMs())) {
            reason = "dedupe";
            if (metrics != null) {
                metrics.onDedupeDrop();
            }
            log.info("[Feedback] 去重命中，跳过回流 kb={} query={} window={}s",
                    kbId, abbreviate(query), props.dedupeWindowMs() / 1000);
        }

        boolean accepted = false;
        String reflow = "skipped";
        if (reason == null) {
            accepted = dispatcher.submit(feedback);
            reflow = accepted ? "queued" : "queue-full";
            if (!accepted) {
                reason = "queue-full";
            }
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("accepted", true);
        view.put("kbId", kbId);
        view.put("feedbackType", feedback.type().name());
        view.put("sessionId", feedback.sessionId());
        view.put("messageId", feedback.messageId());
        view.put("traceId", traceId);
        view.put("reflow", reflow);
        view.put("queued", accepted);
        view.put("skipReason", reason);
        view.put("queueDepth", dispatcher.depth());
        log.info("[Feedback] 受理 kb={} type={} user={} session={} reflow={} reason={} depth={}",
                kbId, feedback.type(), userId, feedback.sessionId(), reflow, reason, dispatcher.depth());
        return view;
    }

    /**
     * 反馈列表/空间汇总（rag_retrieval_sample 中 source=USER_FEEDBACK）。
     *
     * @param userId    当前用户
     * @param kbId      空间（可空：仅看本人）
     * @param sessionId 会话过滤
     * @param type      反馈类型过滤
     * @param page      页码（0 起）
     * @param size      页大小
     * @return 分页视图
     */
    public Map<String, Object> list(String userId, String kbId, String sessionId, String type,
                                    int page, int size) {
        FeedbackProperties props = props();
        int safeSize = Math.max(1, Math.min(size <= 0 ? 20 : size, props.effectiveMaxPageSize()));
        int safePage = Math.max(0, page);
        boolean admin = rbac.isPlatformAdmin(userId);
        boolean spaceAdmin = admin;
        if (kbId != null && !kbId.isBlank()) {
            rbac.require(kbId, userId, KbRole.READER, false, "feedback.list", null);
            KbRole role = rbac.roleOf(kbId, userId);
            spaceAdmin = admin || (role != null && role.atLeast(KbRole.ADMIN));
            if (!spaceAdmin && (sessionId == null || sessionId.isBlank())) {
                throw new KbAccessDeniedException("查看空间反馈汇总需要空间 ADMIN/OWNER 或平台管理员权限");
            }
        }
        if (!spaceAdmin && sessionId != null && !sessionId.isBlank()) {
            requireOwnSession(parseLong(sessionId), userId);
        }
        String scope = spaceAdmin ? "ALL" : "SELF";
        String operatorFilter = spaceAdmin ? null : userId;
        FeedbackTypeEnum typeFilter = type == null || type.isBlank() ? null : FeedbackTypeEnum.from(type);

        Specification<RetrievalSampleEntity> spec = (root, query, cb) -> {
            List<Predicate> ps = new ArrayList<>();
            ps.add(cb.equal(root.get("source"), FeedbackReflowWriter.SOURCE_USER_FEEDBACK));
            if (kbId != null && !kbId.isBlank()) {
                ps.add(cb.equal(root.get("kbId"), kbId));
            }
            if (sessionId != null && !sessionId.isBlank()) {
                ps.add(cb.equal(root.get("sessionId"), sessionId));
            }
            if (typeFilter != null) {
                ps.add(cb.equal(root.get("feedbackType"), typeFilter.name()));
            }
            if (operatorFilter != null) {
                ps.add(cb.equal(root.get("operator"), operatorFilter));
            }
            return cb.and(ps.toArray(new Predicate[0]));
        };
        Page<RetrievalSampleEntity> p = sampleRepository.findAll(spec,
                PageRequest.of(safePage, safeSize, Sort.by(Sort.Direction.DESC, "sampleId")));
        List<Map<String, Object>> items = new ArrayList<>();
        for (RetrievalSampleEntity e : p.getContent()) {
            items.add(item(e, false));
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("scope", scope);
        view.put("kbId", kbId);
        view.put("sessionId", sessionId);
        view.put("total", p.getTotalElements());
        view.put("page", safePage);
        view.put("size", safeSize);
        view.put("pages", p.getTotalPages());
        view.put("typeCounts", typeCounts(kbId, spaceAdmin ? null : userId));
        view.put("items", items);
        return view;
    }

    /**
     * 待回流样本统计（EDITOR+）。
     *
     * @param userId 当前用户
     * @param kbId   空间
     * @return 统计视图
     */
    public Map<String, Object> backlog(String userId, String kbId) {
        if (kbId == null || kbId.isBlank()) {
            throw new BizException(ErrorCode.FEEDBACK_INVALID, "kbId 不能为空");
        }
        rbac.require(kbId, userId, KbRole.EDITOR, false, "feedback.backlog", null);
        FeedbackProperties props = props();
        long total = safeCount(() -> sampleRepository.countByKbIdAndSource(kbId, FeedbackReflowWriter.SOURCE_USER_FEEDBACK));
        long today = safeCount(() -> sampleRepository.countByKbIdAndSourceAndCreatedAtGreaterThanEqual(
                kbId, FeedbackReflowWriter.SOURCE_USER_FEEDBACK, LocalDate.now().atStartOfDay()));
        int limit = props.effectiveDailyLimit();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("kbId", kbId);
        view.put("source", FeedbackReflowWriter.SOURCE_USER_FEEDBACK);
        view.put("totalReflowed", total);
        view.put("reflowedToday", today);
        view.put("dailyLimit", limit);
        view.put("remainingToday", limit <= 0 ? -1 : Math.max(0, limit - today));
        view.put("dedupeWindowKeys", deduper.size());
        view.put("enabled", props.isEnabled());
        view.put("reflowEnabled", props.isReflowEnabled());
        view.put("queueDepth", dispatcher.depth());
        view.put("submitted", dispatcher.submitted());
        view.put("reflowed", dispatcher.reflowed());
        view.put("dropped", dispatcher.dropped());
        view.put("failed", dispatcher.failed());
        view.put("retried", dispatcher.retried());
        view.put("metrics", metrics == null ? Map.of() : metrics.snapshot());
        return view;
    }

    /**
     * 运行状态。
     *
     * @param userId 当前用户
     * @return 状态视图
     */
    public Map<String, Object> status(String userId) {
        FeedbackProperties props = props();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("enabled", props.isEnabled());
        view.put("reflowEnabled", props.isReflowEnabled());
        view.put("editorReflowOnly", props.isEditorReflowOnly());
        view.put("dedupeWindowSeconds", props.effectiveDedupeWindowSeconds());
        view.put("dailyReflowLimitPerKb", props.effectiveDailyLimit());
        view.put("queueSize", props.effectiveQueueSize());
        view.put("maxRetries", props.effectiveMaxRetries());
        view.put("retryBackoffMs", props.effectiveRetryBackoffMs());
        view.put("maxRemarkLength", props.effectiveMaxRemarkLength());
        view.put("sampleTopChunks", props.effectiveTopChunks());
        view.put("auditEnabled", props.isAuditEnabled());
        view.put("metricsEnabled", props.isMetricsEnabled());
        view.put("platformAdmin", rbac.isPlatformAdmin(userId));
        view.put("queue", Map.of("depth", dispatcher.depth(), "limit", dispatcher.queueLimit(),
                "submitted", dispatcher.submitted(), "reflowed", dispatcher.reflowed(),
                "dropped", dispatcher.dropped(), "failed", dispatcher.failed(),
                "retried", dispatcher.retried()));
        view.put("dedupeKeys", deduper.size());
        view.put("metrics", metrics == null ? Map.of() : metrics.snapshot());
        view.put("sampleSources", List.of(FeedbackReflowWriter.SOURCE_AUTO_SAMPLE,
                FeedbackReflowWriter.SOURCE_USER_FEEDBACK));
        return view;
    }

    private Map<String, Object> item(RetrievalSampleEntity e, boolean withPayload) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("sampleId", e.getSampleId());
        v.put("kbId", e.getKbId());
        v.put("expId", e.getExpId());
        v.put("version", e.getVersion());
        v.put("source", e.getSource());
        v.put("feedbackType", e.getFeedbackType());
        v.put("sessionId", e.getSessionId());
        v.put("messageId", e.getMessageId());
        v.put("operator", e.getOperator());
        v.put("query", e.getQueryText());
        v.put("strategySig", e.getStrategySig());
        v.put("experimentSig", e.getExperimentSig());
        v.put("cacheStatus", e.getCacheStatus());
        v.put("traceId", e.getTraceId());
        v.put("latencyMs", e.getLatencyMs());
        v.put("hitCount", e.getHitCount());
        v.put("createdAt", e.getCreatedAt());
        if (withPayload) {
            v.put("recallJson", e.getRecallJson());
            v.put("fusedJson", e.getFusedJson());
        }
        return v;
    }

    private Map<String, Long> typeCounts(String kbId, String operator) {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (FeedbackTypeEnum t : FeedbackTypeEnum.values()) {
            counts.put(t.name(), 0L);
        }
        try {
            List<RetrievalSampleEntity> all = sampleRepository.findAll((root, query, cb) -> {
                List<Predicate> ps = new ArrayList<>();
                ps.add(cb.equal(root.get("source"), FeedbackReflowWriter.SOURCE_USER_FEEDBACK));
                if (kbId != null && !kbId.isBlank()) {
                    ps.add(cb.equal(root.get("kbId"), kbId));
                }
                if (operator != null) {
                    ps.add(cb.equal(root.get("operator"), operator));
                }
                return cb.and(ps.toArray(new Predicate[0]));
            });
            for (RetrievalSampleEntity e : all) {
                if (e.getFeedbackType() != null) {
                    counts.merge(e.getFeedbackType(), 1L, Long::sum);
                }
            }
        } catch (Exception e) {
            log.warn("[Feedback] 反馈类型统计失败（忽略） err={}", e.getMessage());
        }
        return counts;
    }

    private boolean canReflowByRole(String kbId, String userId) {
        if (rbac.isPlatformAdmin(userId)) {
            return true;
        }
        KbRole role = rbac.roleOf(kbId, userId);
        return role != null && role.atLeast(KbRole.EDITOR);
    }

    private void requireOwnSession(Long sessionId, String userId) {
        if (sessionId == null) {
            return;
        }
        com.rag.agent.toolkit.session.SessionManager manager =
                sessionProvider == null ? null : sessionProvider.getIfAvailable();
        if (manager == null || !manager.isEnabled()) {
            return;
        }
        try {
            manager.requireSession(sessionId, userId, false);
        } catch (com.rag.agent.toolkit.session.SessionAccessDeniedException e) {
            throw new KbAccessDeniedException("无权提交或查看他人会话的反馈");
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new BizException(ErrorCode.SESSION_NOT_FOUND, "会话不存在或已过期: " + sessionId);
        }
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

    private long safeCount(java.util.function.LongSupplier supplier) {
        try {
            return supplier.getAsLong();
        } catch (Exception e) {
            log.warn("[Feedback] 样本计数失败（按 0 处理） err={}", e.getMessage());
            return 0L;
        }
    }

    private static Long parseLong(String value) {
        try {
            return value == null || value.isBlank() ? null : Long.valueOf(value.trim());
        } catch (NumberFormatException e) {
            throw new BizException(ErrorCode.FEEDBACK_INVALID, "sessionId 必须为数字: " + value);
        }
    }

    private static String blankTo(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static String abbreviate(String query) {
        if (query == null) {
            return "";
        }
        return query.length() <= 40 ? query : query.substring(0, 40) + "...";
    }
}
