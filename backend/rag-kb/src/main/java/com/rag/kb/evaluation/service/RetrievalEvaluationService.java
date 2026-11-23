package com.rag.kb.evaluation.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.kb.config.EvaluationProperties;
import com.rag.kb.entity.AnnotationScoreEntity;
import com.rag.kb.entity.AnnotationTicketEntity;
import com.rag.kb.entity.EvaluationTaskEntity;
import com.rag.kb.entity.RetrievalSampleEntity;
import com.rag.kb.evaluation.audit.EvaluationAuditSink;
import com.rag.kb.metric.EvaluationMetrics;
import com.rag.kb.repository.AnnotationScoreRepository;
import com.rag.kb.repository.AnnotationTicketRepository;
import com.rag.kb.repository.EvaluationTaskRepository;
import com.rag.kb.repository.RetrievalSampleRepository;
import com.rag.kb.space.KbSpaceService;
import com.rag.kb.space.rbac.KbRbacService;
import com.rag.kb.space.rbac.KbRole;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * ============================================================================
 * 检索质量评估服务 RetrievalEvaluationService（P23 交付物 5 / 门禁③④⑤）
 * ----------------------------------------------------------------------------
 * 职责边界：
 *   - 任务：创建（绑定该空间已采样但未绑定的样本）/ 列表 / 停用；
 *   - 样本：分页查看（按任务、按版本钻取）；
 *   - 工单：分配（样本 × 标注人幂等）、标注人待办；
 *   - 打分：三维 1–5 分 + 备注 + 坏样本标记，同一样本多人打分自动求均值；
 *   - 报表：按 expId + version 分组，输出均分/坏样本率/耗时/缓存命中率（A/B 结论直接可用）；
 *   - 导出：CSV 快照（含签名、traceId、原始召回与融合正文），可离线复现检索条件。
 *
 * 权限（门禁⑤）：
 *   平台 ADMIN → 建任务 / 全量导出 / 跨空间只读；
 *   空间 OWNER/ADMIN → 查看本空间样本 / 分配工单 / 停用任务；
 *   空间 EDITOR → 仅可提交自己被分配的工单打分；
 *   空间 READER / 非成员 → 1003（拒绝，不是静默过滤）。
 * ============================================================================
 */
@Slf4j
@Service
public class RetrievalEvaluationService {

    /** 任务状态：进行中。 */
    public static final String TASK_ACTIVE = "ACTIVE";

    /** 任务状态：已停用（不再派新单，存量可读）。 */
    public static final String TASK_STOPPED = "STOPPED";

    /** 工单状态：待标注。 */
    public static final String TICKET_PENDING = "PENDING";

    /** 工单状态：已提交。 */
    public static final String TICKET_SUBMITTED = "SUBMITTED";

    /** 坏样本类型白名单。 */
    public static final Set<String> BAD_TYPES = Set.of("HALLUCINATION", "IRRELEVANT", "MISSING_DOC");

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final ObjectProvider<EvaluationProperties> propertiesProvider;

    private final EvaluationTaskRepository taskRepository;

    private final RetrievalSampleRepository sampleRepository;

    private final AnnotationTicketRepository ticketRepository;

    private final AnnotationScoreRepository scoreRepository;

    private final KbRbacService rbac;

    private final ObjectProvider<KbSpaceService> spaceService;

    private final ObjectProvider<EvaluationAuditSink> auditSink;

    private final ObjectProvider<EvaluationMetrics> metricsProvider;

    private final ObjectProvider<ObjectMapper> objectMapper;

    public RetrievalEvaluationService(ObjectProvider<EvaluationProperties> propertiesProvider,
                                      EvaluationTaskRepository taskRepository,
                                      RetrievalSampleRepository sampleRepository,
                                      AnnotationTicketRepository ticketRepository,
                                      AnnotationScoreRepository scoreRepository,
                                      KbRbacService rbac,
                                      ObjectProvider<KbSpaceService> spaceService,
                                      ObjectProvider<EvaluationAuditSink> auditSink,
                                      ObjectProvider<EvaluationMetrics> metricsProvider,
                                      ObjectProvider<ObjectMapper> objectMapper) {
        this.propertiesProvider = propertiesProvider;
        this.taskRepository = taskRepository;
        this.sampleRepository = sampleRepository;
        this.ticketRepository = ticketRepository;
        this.scoreRepository = scoreRepository;
        this.rbac = rbac;
        this.spaceService = spaceService;
        this.auditSink = auditSink;
        this.metricsProvider = metricsProvider;
        this.objectMapper = objectMapper;
    }

    // ========================================================================
    // 任务
    // ========================================================================

    /**
     * 创建评估任务（平台 ADMIN 专属）。
     *
     * @param userId     操作人
     * @param taskName   任务名
     * @param kbId       空间
     * @param expId      实验 ID（可空=全部）
     * @param sampleLimit 绑定样本上限（空=默认）
     * @param note       备注
     * @return 任务视图
     */
    @Transactional
    public Map<String, Object> createTask(String userId, String taskName, String kbId, String expId,
                                          Integer sampleLimit, String note) {
        EvaluationProperties props = props();
        if (kbId == null || kbId.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "kbId 不能为空");
        }
        if (taskName == null || taskName.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "taskName 不能为空");
        }
        if (!rbac.isPlatformAdmin(userId)) {
            // 建任务是平台侧动作：空间 OWNER 也不允许（门禁⑤）
            throw new BizException(ErrorCode.FORBIDDEN, "创建评估任务需要平台管理员权限");
        }
        String traceId = "evaluation-" + UUID.randomUUID().toString().substring(0, 8);
        LocalDateTime now = LocalDateTime.now();
        EvaluationTaskEntity task = new EvaluationTaskEntity();
        task.setTaskName(taskName.trim());
        task.setKbId(kbId.trim());
        task.setExpId(expId == null || expId.isBlank() ? null : expId.trim());
        task.setStatus(TASK_ACTIVE);
        int limit = sampleLimit == null || sampleLimit <= 0 ? 200 : Math.min(sampleLimit, 5000);
        task.setSampleLimit(limit);
        task.setNote(note);
        task.setCreatedBy(userId);
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        task = taskRepository.save(task);

        // 把该空间「已采样但未绑定任务」的样本回填到任务（时间倒序取 limit 条）
        List<RetrievalSampleEntity> unbound = sampleRepository
                .findByKbIdAndTaskIdIsNullOrderBySampleIdDesc(task.getKbId(), PageRequest.of(0, limit));
        int bound = 0;
        if (!unbound.isEmpty()) {
            List<Long> ids = unbound.stream().map(RetrievalSampleEntity::getSampleId).collect(Collectors.toList());
            bound = sampleRepository.bindTask(task.getTaskId(), ids);
        }
        audit("EVALUATION_TASK_CREATED", task.getTaskId(), null, userId,
                "kb=" + task.getKbId() + " exp=" + task.getExpId() + " limit=" + limit + " bound=" + bound);
        log.info("[Evaluation] 任务创建 taskId={} kb={} exp={} limit={} 回填样本={} operator={}",
                task.getTaskId(), task.getKbId(), task.getExpId(), limit, bound, userId);
        Map<String, Object> view = taskView(task);
        view.put("boundSamples", bound);
        view.put("traceId", traceId);
        return view;
    }

    /**
     * 任务列表（平台 ADMIN 全量；其他用户仅见自己 role≥ADMIN 的空间）。
     *
     * @param userId 操作人
     * @param kbId   可选空间过滤
     * @return 任务视图列表
     */
    public List<Map<String, Object>> listTasks(String userId, String kbId) {
        boolean platformAdmin = rbac.isPlatformAdmin(userId);
        Set<String> managed = managedKbIds(userId);
        List<EvaluationTaskEntity> tasks;
        if (kbId != null && !kbId.isBlank()) {
            if (!platformAdmin && !managed.contains(kbId.trim())) {
                throw new BizException(ErrorCode.FORBIDDEN, "需要 ADMIN 才能查看该空间的评估任务");
            }
            tasks = taskRepository.findByKbIdOrderByTaskIdDesc(kbId.trim());
        } else if (platformAdmin) {
            tasks = taskRepository.findAllByOrderByTaskIdDesc();
        } else {
            tasks = new ArrayList<>();
            for (String kb : managed) {
                tasks.addAll(taskRepository.findByKbIdOrderByTaskIdDesc(kb));
            }
            tasks.sort(Comparator.comparing(EvaluationTaskEntity::getTaskId).reversed());
        }
        List<Map<String, Object>> out = new ArrayList<>(tasks.size());
        for (EvaluationTaskEntity task : tasks) {
            Map<String, Object> view = taskView(task);
            view.put("sampleCount", sampleRepository.countByTaskId(task.getTaskId()));
            view.put("ticketCount", ticketRepository.countByTaskId(task.getTaskId()));
            view.put("submittedTickets", ticketRepository.countByTaskIdAndStatus(task.getTaskId(), TICKET_SUBMITTED));
            out.add(view);
        }
        return out;
    }

    /**
     * 停用任务（不再分配新工单；存量工单与样本可读）。
     *
     * @param userId 操作人
     * @param taskId 任务
     * @return 任务视图
     */
    @Transactional
    public Map<String, Object> stopTask(String userId, Long taskId) {
        EvaluationTaskEntity task = requireTask(taskId);
        rbac.require(task.getKbId(), userId, KbRole.ADMIN, true, "evaluation-task-stop", traceId());
        task.setStatus(TASK_STOPPED);
        task.setUpdatedAt(LocalDateTime.now());
        task = taskRepository.save(task);
        audit("EVALUATION_TASK_STOPPED", task.getTaskId(), null, userId, "kb=" + task.getKbId());
        log.info("[Evaluation] 任务停用 taskId={} operator={}", task.getTaskId(), userId);
        return taskView(task);
    }

    // ========================================================================
    // 样本
    // ========================================================================

    /**
     * 任务样本分页（可分层：空间 READER 只读；非成员 1003）。
     *
     * @param userId  操作人
     * @param taskId  任务
     * @param version 可选版本过滤
     * @param page    页码（0 起，与 P12 一致）
     * @param size    页大小
     * @return 分页视图
     */
    public Map<String, Object> samples(String userId, Long taskId, String version, int page, int size) {
        EvaluationTaskEntity task = requireTask(taskId);
        rbac.require(task.getKbId(), userId, KbRole.READER, false, "evaluation-sample-list", traceId());
        int safeSize = Math.max(1, Math.min(size <= 0 ? 20 : size, props().effectiveMaxPageSize()));
        int safePage = Math.max(0, page);
        PageRequest pageable = PageRequest.of(safePage, safeSize);
        Page<RetrievalSampleEntity> result = (version == null || version.isBlank())
                ? sampleRepository.findByTaskId(taskId, pageable)
                : sampleRepository.findByTaskIdAndVersion(taskId, version, pageable);
        List<Map<String, Object>> items = new ArrayList<>(result.getNumberOfElements());
        for (RetrievalSampleEntity sample : result.getContent()) {
            items.add(sampleView(sample, true));
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("taskId", taskId);
        view.put("total", result.getTotalElements());
        view.put("page", safePage);
        view.put("size", safeSize);
        view.put("pages", result.getTotalPages());
        view.put("version", version);
        view.put("items", items);
        return view;
    }

    // ========================================================================
    // 工单
    // ========================================================================

    /**
     * 分配标注工单（空间 OWNER/ADMIN；受派人需 role≥EDITOR；样本 × 标注人幂等）。
     *
     * @param userId    操作人
     * @param taskId    任务
     * @param sampleIds 样本 ID 列表
     * @param assignee  标注人
     * @return 分配结果
     */
    @Transactional
    public Map<String, Object> assign(String userId, Long taskId, List<Long> sampleIds, String assignee) {
        EvaluationProperties props = props();
        if (!props.isEnabled() || !props.isAnnotationEnabled()) {
            throw new BizException(ErrorCode.FORBIDDEN, "评估功能或标注功能已关闭（rag.retrieval.evaluation.*）");
        }
        EvaluationTaskEntity task = requireTask(taskId);
        if (TASK_STOPPED.equals(task.getStatus())) {
            throw new BizException(ErrorCode.EVAL_TICKET_INVALID, "任务已停用，不再分配新工单: " + taskId);
        }
        rbac.require(task.getKbId(), userId, KbRole.ADMIN, true, "evaluation-ticket-assign", traceId());
        if (assignee == null || assignee.isBlank()) {
            throw new BizException(ErrorCode.EVAL_TICKET_INVALID, "assignee 不能为空");
        }
        KbRole assigneeRole = rbac.roleOf(task.getKbId(), assignee);
        if (assigneeRole == null || !assigneeRole.atLeast(KbRole.EDITOR)) {
            throw new BizException(ErrorCode.EVAL_TICKET_INVALID,
                    "标注人需要空间 EDITOR 及以上角色，当前=" + (assigneeRole == null ? "无成员身份" : assigneeRole));
        }
        if (sampleIds == null || sampleIds.isEmpty()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "sampleIds 不能为空");
        }
        Map<Long, RetrievalSampleEntity> samples = sampleRepository.findBySampleIdIn(sampleIds).stream()
                .collect(Collectors.toMap(RetrievalSampleEntity::getSampleId, s -> s));
        int assigned = 0;
        List<Long> skipped = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();
        for (Long sampleId : sampleIds) {
            RetrievalSampleEntity sample = samples.get(sampleId);
            if (sample == null || sample.getTaskId() == null || !sample.getTaskId().equals(taskId)) {
                skipped.add(sampleId);
                continue;
            }
            AnnotationTicketEntity ticket = ticketRepository.findBySampleIdAndAssignee(sampleId, assignee)
                    .orElseGet(() -> {
                        AnnotationTicketEntity fresh = new AnnotationTicketEntity();
                        fresh.setTaskId(taskId);
                        fresh.setSampleId(sampleId);
                        fresh.setAssignee(assignee);
                        return fresh;
                    });
            if (ticket.getTicketId() == null) {
                ticket.setAssigner(userId);
                ticket.setStatus(TICKET_PENDING);
                ticket.setCreatedAt(now);
            }
            ticket.setUpdatedAt(now);
            ticketRepository.save(ticket);
            assigned++;
        }
        audit("EVALUATION_TICKET_ASSIGNED", taskId, null, userId,
                "assignee=" + assignee + " assigned=" + assigned + " skipped=" + skipped.size());
        log.info("[Evaluation] 工单分配 taskId={} assignee={} assigned={} skipped={} operator={}",
                taskId, assignee, assigned, skipped, userId);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("taskId", taskId);
        view.put("assignee", assignee);
        view.put("assigned", assigned);
        view.put("skipped", skipped);
        return view;
    }

    /**
     * 标注人待办工单（含样本摘要）。
     *
     * @param userId 标注人
     * @return 工单列表
     */
    public List<Map<String, Object>> myTickets(String userId) {
        List<AnnotationTicketEntity> tickets = ticketRepository
                .findByAssigneeAndStatusOrderByTicketIdAsc(userId, TICKET_PENDING);
        if (tickets.isEmpty()) {
            return List.of();
        }
        List<Long> sampleIds = tickets.stream().map(AnnotationTicketEntity::getSampleId).collect(Collectors.toList());
        Map<Long, RetrievalSampleEntity> samples = sampleRepository.findBySampleIdIn(sampleIds).stream()
                .collect(Collectors.toMap(RetrievalSampleEntity::getSampleId, s -> s));
        List<Map<String, Object>> out = new ArrayList<>(tickets.size());
        for (AnnotationTicketEntity ticket : tickets) {
            RetrievalSampleEntity sample = samples.get(ticket.getSampleId());
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("ticketId", ticket.getTicketId());
            view.put("taskId", ticket.getTaskId());
            view.put("sampleId", ticket.getSampleId());
            view.put("status", ticket.getStatus());
            view.put("createdAt", format(ticket.getCreatedAt()));
            if (sample != null) {
                view.put("kbId", sample.getKbId());
                view.put("expId", sample.getExpId());
                view.put("version", sample.getVersion());
                view.put("query", sample.getQueryText());
                view.put("fused", parseJson(sample.getFusedJson()));
            }
            out.add(view);
        }
        return out;
    }

    // ========================================================================
    // 打分
    // ========================================================================

    /**
     * 提交打分（三维 1–5 分；同一样本多人打分自动求均值）。
     *
     * @param userId         标注人
     * @param sampleId       样本
     * @param recallScore    召回完整性
     * @param precisionScore 结果精准度
     * @param usefulnessScore 答案有用性
     * @param remark         备注
     * @param badSample      是否坏样本
     * @param badType        坏样本类型（HALLUCINATION/IRRELEVANT/MISSING_DOC）
     * @return 打分结果 + 样本均值
     */
    @Transactional
    public Map<String, Object> submitScore(String userId, Long sampleId, Integer recallScore,
                                           Integer precisionScore, Integer usefulnessScore,
                                           String remark, Boolean badSample, String badType) {
        EvaluationProperties props = props();
        if (!props.isEnabled() || !props.isAnnotationEnabled()) {
            throw new BizException(ErrorCode.FORBIDDEN, "评估功能或标注功能已关闭（rag.retrieval.evaluation.*）");
        }
        validateScore(recallScore, "召回完整性");
        validateScore(precisionScore, "结果精准度");
        validateScore(usefulnessScore, "答案有用性");
        RetrievalSampleEntity sample = sampleRepository.findById(sampleId)
                .orElseThrow(() -> new BizException(ErrorCode.EVAL_SCORE_INVALID, "样本不存在: " + sampleId));
        AnnotationTicketEntity ticket = ticketRepository.findBySampleIdAndAssignee(sampleId, userId).orElse(null);
        boolean platformAdmin = rbac.isPlatformAdmin(userId);
        if (ticket == null && !platformAdmin) {
            throw new BizException(ErrorCode.EVAL_SCORE_INVALID,
                    "没有分配给你的标注工单，无法打分（样本 " + sampleId + "）");
        }
        // 空间 EDITOR 及以上才有标注资格；READER 直接 1003（门禁⑤）
        rbac.require(sample.getKbId(), userId, KbRole.EDITOR, true, "evaluation-score-submit", traceId());
        boolean bad = Boolean.TRUE.equals(badSample);
        String normalizedType = null;
        if (bad) {
            normalizedType = badType == null || badType.isBlank()
                    ? "IRRELEVANT" : badType.trim().toUpperCase(Locale.ROOT);
            if (!BAD_TYPES.contains(normalizedType)) {
                throw new BizException(ErrorCode.EVAL_SCORE_INVALID,
                        "badType 非法（可选=" + BAD_TYPES + "），当前=" + badType);
            }
        }
        LocalDateTime now = LocalDateTime.now();
        AnnotationScoreEntity score = scoreRepository.findBySampleIdAndAnnotator(sampleId, userId)
                .orElseGet(AnnotationScoreEntity::new);
        boolean created = score.getScoreId() == null;
        score.setTicketId(ticket == null ? null : ticket.getTicketId());
        score.setSampleId(sampleId);
        score.setAnnotator(userId);
        score.setRecallScore(recallScore);
        score.setPrecisionScore(precisionScore);
        score.setUsefulnessScore(usefulnessScore);
        score.setRemark(remark);
        score.setBadSample(bad);
        score.setBadType(normalizedType);
        if (created) {
            score.setCreatedAt(now);
        }
        score = scoreRepository.save(score);
        if (ticket != null) {
            ticket.setStatus(TICKET_SUBMITTED);
            ticket.setUpdatedAt(now);
            ticketRepository.save(ticket);
        }
        EvaluationMetrics metrics = metricsProvider == null ? null : metricsProvider.getIfAvailable();
        if (metrics != null) {
            metrics.onScore("recall", recallScore);
            metrics.onScore("precision", precisionScore);
            metrics.onScore("usefulness", usefulnessScore);
            if (bad && normalizedType != null) {
                metrics.onBadSample(normalizedType);
            }
        }
        audit("EVALUATION_SCORE_SUBMITTED", sample.getTaskId(), sampleId, userId,
                "recall=" + recallScore + " precision=" + precisionScore + " usefulness=" + usefulnessScore
                        + " bad=" + bad + (normalizedType == null ? "" : " badType=" + normalizedType));
        List<AnnotationScoreEntity> all = scoreRepository.findBySampleIdOrderByScoreIdAsc(sampleId);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("scoreId", score.getScoreId());
        view.put("sampleId", sampleId);
        view.put("annotator", userId);
        view.put("recallScore", recallScore);
        view.put("precisionScore", precisionScore);
        view.put("usefulnessScore", usefulnessScore);
        view.put("badSample", bad);
        view.put("badType", normalizedType);
        view.put("created", created);
        view.put("sampleAvg", avgScores(all));
        view.put("annotators", all.size());
        log.info("[Evaluation] 打分提交 sampleId={} annotator={} scores={}/{}/{} bad={} 样本标注人数={}",
                sampleId, userId, recallScore, precisionScore, usefulnessScore, bad, all.size());
        return view;
    }

    // ========================================================================
    // 报表
    // ========================================================================

    /**
     * A/B 分组对比报表（门禁④）：按 expId + version 拆分基线/variant。
     *
     * @param userId 操作人（需空间 READER 及以上）
     * @param taskId 任务（与 kbId 二选一）
     * @param kbId   空间（taskId 为空时必填）
     * @param expId  实验过滤（可空）
     * @return 报表
     */
    public Map<String, Object> report(String userId, Long taskId, String kbId, String expId) {
        List<RetrievalSampleEntity> samples;
        Long effectiveTaskId = null;
        String effectiveKb;
        if (taskId != null) {
            EvaluationTaskEntity task = requireTask(taskId);
            rbac.require(task.getKbId(), userId, KbRole.READER, false, "evaluation-report", traceId());
            effectiveTaskId = taskId;
            effectiveKb = task.getKbId();
            samples = sampleRepository.findByTaskIdOrderBySampleIdAsc(taskId);
        } else {
            if (kbId == null || kbId.isBlank()) {
                throw new BizException(ErrorCode.BAD_REQUEST, "taskId 与 kbId 至少提供一个");
            }
            rbac.require(kbId, userId, KbRole.READER, false, "evaluation-report", traceId());
            effectiveKb = kbId;
            samples = (expId == null || expId.isBlank())
                    ? sampleRepository.findByKbIdOrderBySampleIdAsc(kbId)
                    : sampleRepository.findByKbIdAndExpIdOrderBySampleIdAsc(kbId, expId);
        }
        int cap = props().effectiveExportMaxRows();
        if (samples.size() > cap) {
            samples = samples.subList(0, cap);
        }
        Map<Long, List<AnnotationScoreEntity>> scoresBySample = loadScores(samples);
        Map<String, List<RetrievalSampleEntity>> grouped = new LinkedHashMap<>();
        for (RetrievalSampleEntity sample : samples) {
            String key = nullTo(sample.getExpId(), "baseline") + "|" + nullTo(sample.getVersion(), "baseline");
            grouped.computeIfAbsent(key, k -> new ArrayList<>()).add(sample);
        }
        List<Map<String, Object>> groups = new ArrayList<>(grouped.size());
        for (Map.Entry<String, List<RetrievalSampleEntity>> entry : grouped.entrySet()) {
            String[] parts = entry.getKey().split("\\|", 2);
            groups.add(groupView(parts[0], parts[1], entry.getValue(), scoresBySample));
        }
        groups.sort(Comparator.comparing(g -> String.valueOf(g.get("version"))));
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("taskId", effectiveTaskId);
        view.put("kbId", effectiveKb);
        view.put("expId", expId);
        view.put("totalSamples", samples.size());
        view.put("groupCount", groups.size());
        view.put("groups", groups);
        view.put("generatedAt", LocalDateTime.now().format(TS));
        return view;
    }

    private Map<String, Object> groupView(String expId, String version, List<RetrievalSampleEntity> samples,
                                          Map<Long, List<AnnotationScoreEntity>> scoresBySample) {
        double sumRecall = 0;
        double sumPrecision = 0;
        double sumUsefulness = 0;
        int annotated = 0;
        int badSamples = 0;
        int cacheHits = 0;
        int scoreCount = 0;
        List<Long> latencies = new ArrayList<>(samples.size());
        for (RetrievalSampleEntity sample : samples) {
            if (sample.getLatencyMs() != null) {
                latencies.add((long) sample.getLatencyMs());
            }
            String cache = sample.getCacheStatus();
            if ("HIT_L1".equals(cache) || "HIT_L2".equals(cache)) {
                cacheHits++;
            }
            List<AnnotationScoreEntity> scores = scoresBySample.getOrDefault(sample.getSampleId(), List.of());
            if (!scores.isEmpty()) {
                annotated++;
                for (AnnotationScoreEntity score : scores) {
                    sumRecall += score.getRecallScore();
                    sumPrecision += score.getPrecisionScore();
                    sumUsefulness += score.getUsefulnessScore();
                    scoreCount++;
                    if (Boolean.TRUE.equals(score.getBadSample())) {
                        badSamples++;
                        break;
                    }
                }
            }
        }
        int n = Math.max(1, samples.size());
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("expId", expId);
        view.put("version", version);
        view.put("samples", samples.size());
        view.put("annotatedSamples", annotated);
        view.put("annotationCount", scoreCount);
        view.put("avgRecall", round(scoreCount == 0 ? 0 : sumRecall / scoreCount));
        view.put("avgPrecision", round(scoreCount == 0 ? 0 : sumPrecision / scoreCount));
        view.put("avgUsefulness", round(scoreCount == 0 ? 0 : sumUsefulness / scoreCount));
        view.put("badSampleCount", badSamples);
        view.put("badSampleRate", round((double) badSamples / n));
        view.put("avgLatencyMs", round(avgLong(latencies)));
        view.put("p95LatencyMs", p95(latencies));
        view.put("cacheHitRate", round((double) cacheHits / n));
        return view;
    }

    // ========================================================================
    // 导出
    // ========================================================================

    /**
     * 导出 CSV 快照（平台 ADMIN 专属；含全部签名 + 原始召回 + 融合正文）。
     *
     * @param userId 操作人
     * @param taskId 任务
     * @return CSV 文本
     */
    public String exportCsv(String userId, Long taskId) {
        EvaluationTaskEntity task = requireTask(taskId);
        if (!rbac.isPlatformAdmin(userId)) {
            throw new BizException(ErrorCode.FORBIDDEN, "导出评估报表需要平台管理员权限");
        }
        int cap = props().effectiveExportMaxRows();
        List<RetrievalSampleEntity> samples = sampleRepository.findByTaskIdOrderBySampleIdAsc(taskId);
        boolean truncated = samples.size() > cap;
        if (truncated) {
            samples = samples.subList(0, cap);
        }
        StringBuilder sb = new StringBuilder(64 * 1024);
        sb.append("sampleId,kbId,expId,version,query,strategySig,experimentSig,cacheStatus,traceId,")
                .append("latencyMs,hitCount,source,feedbackType,sessionId,messageId,operator,")
                .append("recallJson,fusedJson\n");
        for (RetrievalSampleEntity s : samples) {
            sb.append(s.getSampleId()).append(',')
                    .append(csv(s.getKbId())).append(',')
                    .append(csv(s.getExpId())).append(',')
                    .append(csv(s.getVersion())).append(',')
                    .append(csv(s.getQueryText())).append(',')
                    .append(csv(s.getStrategySig())).append(',')
                    .append(csv(s.getExperimentSig())).append(',')
                    .append(csv(s.getCacheStatus())).append(',')
                    .append(csv(s.getTraceId())).append(',')
                    .append(s.getLatencyMs() == null ? "" : s.getLatencyMs()).append(',')
                    .append(s.getHitCount() == null ? "" : s.getHitCount()).append(',')
                    .append(csv(s.getSource())).append(',')
                    .append(csv(s.getFeedbackType())).append(',')
                    .append(csv(s.getSessionId())).append(',')
                    .append(csv(s.getMessageId())).append(',')
                    .append(csv(s.getOperator())).append(',')
                    .append(csv(s.getRecallJson())).append(',')
                    .append(csv(s.getFusedJson())).append('\n');
        }
        audit("EVALUATION_EXPORTED", taskId, null, userId,
                "kb=" + task.getKbId() + " rows=" + samples.size() + " truncated=" + truncated);
        log.info("[Evaluation] CSV 导出 taskId={} kb={} rows={} truncated={} operator={}",
                taskId, task.getKbId(), samples.size(), truncated, userId);
        return sb.toString();
    }

    // ========================================================================
    // 状态
    // ========================================================================

    /**
     * 运行态快照（管理接口 /status）。
     *
     * @param userId 操作人
     * @param sampler 采样器（队列深度）
     * @param dispatcher 派发器（计数）
     * @return 状态
     */
    public Map<String, Object> status(String userId,
                                      com.rag.kb.evaluation.sample.RetrievalSampleSampler sampler,
                                      com.rag.kb.evaluation.sample.SampleQueueDispatcher dispatcher) {
        EvaluationProperties props = props();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("enabled", props.isEnabled());
        view.put("sampleRate", props.effectiveSampleRate());
        view.put("queueSize", props.effectiveQueueSize());
        view.put("maxSamplesPerKb", props.effectiveMaxSamplesPerKb());
        view.put("dedupWindowSeconds", props.getDedupWindowSeconds());
        view.put("sampleTopChunks", props.effectiveTopChunks());
        view.put("annotationEnabled", props.isAnnotationEnabled());
        view.put("auditEnabled", props.isAuditEnabled());
        view.put("metricsEnabled", props.isMetricsEnabled());
        view.put("exportMaxRows", props.effectiveExportMaxRows());
        view.put("maxPageSize", props.effectiveMaxPageSize());
        if (dispatcher != null) {
            view.put("queueDepth", dispatcher.depth());
            view.put("submitted", dispatcher.submitted());
            view.put("dropped", dispatcher.dropped());
            view.put("written", dispatcher.written());
            view.put("failed", dispatcher.failed());
        }
        view.put("taskCount", taskRepository.count());
        view.put("sampleCount", sampleRepository.count());
        view.put("ticketCount", ticketRepository.count());
        view.put("scoreCount", scoreRepository.count());
        EvaluationMetrics metrics = metricsProvider == null ? null : metricsProvider.getIfAvailable();
        if (metrics != null) {
            view.put("metrics", metrics.snapshot());
        }
        view.put("operator", userId);
        return view;
    }

    // ========================================================================
    // 内部
    // ========================================================================

    private EvaluationProperties props() {
        EvaluationProperties props = propertiesProvider == null ? null : propertiesProvider.getIfAvailable();
        return props == null ? new EvaluationProperties() : props;
    }

    private EvaluationTaskEntity requireTask(Long taskId) {
        if (taskId == null) {
            throw new BizException(ErrorCode.EVAL_TASK_NOT_FOUND, "taskId 不能为空");
        }
        return taskRepository.findByTaskId(taskId)
                .orElseThrow(() -> new BizException(ErrorCode.EVAL_TASK_NOT_FOUND, "taskId=" + taskId));
    }

    private void validateScore(Integer score, String dimension) {
        if (score == null || score < 1 || score > 5) {
            throw new BizException(ErrorCode.EVAL_SCORE_INVALID,
                    dimension + " 打分必须为 1–5，当前=" + score);
        }
    }

    private Set<String> managedKbIds(String userId) {
        Set<String> out = new LinkedHashSet<>();
        KbSpaceService service = spaceService == null ? null : spaceService.getIfAvailable();
        if (service == null) {
            return out;
        }
        try {
            for (Map<String, Object> row : service.list(userId)) {
                Object kb = row.get("kbId");
                Object role = row.get("role");
                KbRole parsed = KbRole.from(role == null ? null : role.toString());
                if (kb != null && parsed != null && parsed.atLeast(KbRole.ADMIN)) {
                    out.add(kb.toString());
                }
            }
        } catch (Exception e) {
            log.warn("[Evaluation] 空间列表读取失败，按无管理空间处理：{}", e.getMessage());
        }
        return out;
    }

    private Map<Long, List<AnnotationScoreEntity>> loadScores(List<RetrievalSampleEntity> samples) {
        if (samples.isEmpty()) {
            return Map.of();
        }
        List<Long> ids = samples.stream().map(RetrievalSampleEntity::getSampleId).collect(Collectors.toList());
        return scoreRepository.findBySampleIdInOrderBySampleIdAsc(ids).stream()
                .collect(Collectors.groupingBy(AnnotationScoreEntity::getSampleId));
    }

    private Map<String, Object> taskView(EvaluationTaskEntity task) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("taskId", task.getTaskId());
        view.put("taskName", task.getTaskName());
        view.put("kbId", task.getKbId());
        view.put("expId", task.getExpId());
        view.put("status", task.getStatus());
        view.put("sampleLimit", task.getSampleLimit());
        view.put("note", task.getNote());
        view.put("createdBy", task.getCreatedBy());
        view.put("createdAt", format(task.getCreatedAt()));
        view.put("updatedAt", format(task.getUpdatedAt()));
        return view;
    }

    private Map<String, Object> sampleView(RetrievalSampleEntity sample, boolean includePayload) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("sampleId", sample.getSampleId());
        view.put("taskId", sample.getTaskId());
        view.put("kbId", sample.getKbId());
        view.put("expId", sample.getExpId());
        view.put("version", sample.getVersion());
        view.put("query", sample.getQueryText());
        view.put("strategySig", sample.getStrategySig());
        view.put("experimentSig", sample.getExperimentSig());
        view.put("cacheStatus", sample.getCacheStatus());
        view.put("traceId", sample.getTraceId());
        view.put("latencyMs", sample.getLatencyMs());
        view.put("hitCount", sample.getHitCount());
        view.put("source", sample.getSource());
        view.put("feedbackType", sample.getFeedbackType());
        view.put("sessionId", sample.getSessionId());
        view.put("messageId", sample.getMessageId());
        view.put("operator", sample.getOperator());
        view.put("createdAt", format(sample.getCreatedAt()));
        if (includePayload) {
            view.put("recall", parseJson(sample.getRecallJson()));
            view.put("fused", parseJson(sample.getFusedJson()));
            view.put("annotationCount", scoreRepository.countBySampleId(sample.getSampleId()));
            view.put("tickets", ticketRepository.findBySampleIdIn(List.of(sample.getSampleId())).size());
        }
        return view;
    }

    private Object parseJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        ObjectMapper mapper = objectMapper == null ? null : objectMapper.getIfAvailable();
        if (mapper == null) {
            return raw;
        }
        try {
            JsonNode node = mapper.readTree(raw);
            return node;
        } catch (Exception e) {
            return raw;
        }
    }

    private Map<String, Object> avgScores(List<AnnotationScoreEntity> scores) {
        Map<String, Object> view = new LinkedHashMap<>();
        if (scores == null || scores.isEmpty()) {
            view.put("recall", 0.0);
            view.put("precision", 0.0);
            view.put("usefulness", 0.0);
            return view;
        }
        double r = 0;
        double p = 0;
        double u = 0;
        for (AnnotationScoreEntity s : scores) {
            r += s.getRecallScore();
            p += s.getPrecisionScore();
            u += s.getUsefulnessScore();
        }
        int n = scores.size();
        view.put("recall", round(r / n));
        view.put("precision", round(p / n));
        view.put("usefulness", round(u / n));
        return view;
    }

    private void audit(String event, Long taskId, Long sampleId, String operator, String detail) {
        EvaluationAuditSink sink = auditSink == null ? null : auditSink.getIfAvailable();
        if (sink == null) {
            return;
        }
        try {
            sink.onEvent(event, taskId, sampleId, operator, detail);
        } catch (Exception e) {
            log.warn("[Evaluation] 审计埋点失败（忽略） event={} err={}", event, e.getMessage());
        }
    }

    private String traceId() {
        return "evaluation-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static String nullTo(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static double round(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }

    private static double avgLong(List<Long> values) {
        if (values.isEmpty()) {
            return 0;
        }
        long sum = 0;
        for (Long v : values) {
            sum += v;
        }
        return (double) sum / values.size();
    }

    private static long p95(List<Long> values) {
        if (values.isEmpty()) {
            return 0;
        }
        List<Long> sorted = new ArrayList<>(values);
        sorted.sort(Long::compareTo);
        int index = (int) Math.ceil(sorted.size() * 0.95) - 1;
        index = Math.max(0, Math.min(index, sorted.size() - 1));
        return sorted.get(index);
    }

    private static String format(LocalDateTime time) {
        return time == null ? null : time.format(TS);
    }

    /** CSV 字段转义（引号/逗号/换行）。 */
    static String csv(String value) {
        if (value == null) {
            return "";
        }
        String escaped = value.replace("\r", " ").replace("\n", " ");
        if (escaped.contains(",") || escaped.contains("\"") || escaped.contains(";")) {
            return "\"" + escaped.replace("\"", "\"\"") + "\"";
        }
        return escaped;
    }

    /** CSV 下载字节（带 UTF-8 BOM，Excel 直接可读）。 */
    public byte[] csvBytes(String csv) {
        byte[] body = csv.getBytes(StandardCharsets.UTF_8);
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        byte[] out = new byte[bom.length + body.length];
        System.arraycopy(bom, 0, out, 0, bom.length);
        System.arraycopy(body, 0, out, bom.length, body.length);
        return out;
    }
}
