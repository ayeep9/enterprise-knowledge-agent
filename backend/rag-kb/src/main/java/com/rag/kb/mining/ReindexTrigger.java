package com.rag.kb.mining;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.kb.entity.ReindexTaskEntity;
import com.rag.kb.repository.ReindexTaskRepository;
import com.rag.common.repository.DocumentRepository;
import com.rag.kb.diagnose.AlarmTicketService;
import com.rag.kb.diagnose.rule.MetricSnapshot;
import com.rag.kb.diagnose.rule.RootCauseType;
import com.rag.kb.diagnose.rule.RuleFinding;
import com.rag.kb.entity.RetrievalSampleEntity;
import com.rag.kb.repository.RetrievalSampleRepository;
import com.rag.rag.doc.DocService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;

/**
 * ============================================================================
 * 增量重索引触发器 ReindexTrigger（P29 交付物 4）
 * ----------------------------------------------------------------------------
 * 触发条件（窗口内，全部满足）：
 *   样本数 ≥ reindex-min-samples 且 难例数 ≥ reindex-min-hard-cases 且
 *   坏样本率 ≥ reindex-bad-rate-threshold。
 * 幂等：唯一键 = kbId + 窗口指纹（windowHours 对齐的 epoch 桶），同窗口已存在
 *   非 CANCELLED 任务则直接返回既有任务；冷却期内直接拒绝。
 * 执行：单线程后台，逐篇调用 DocService.reindexDocument（删除旧切片→重切分→
 *   重向量化→重建 BM25），每篇后校验是否被手动撤销；失败只告警，不影响在线。
 * ============================================================================
 */
@Slf4j
public class ReindexTrigger {

    /** 状态常量。 */
    public static final String PENDING = "PENDING";
    public static final String RUNNING = "RUNNING";
    public static final String SUCCESS = "SUCCESS";
    public static final String FAILED = "FAILED";
    public static final String CANCELLED = "CANCELLED";

    private final MiningProperties properties;

    private final ReindexTaskRepository taskRepository;

    private final RetrievalSampleRepository sampleRepository;

    private final DocumentRepository documentRepository;

    private final ObjectProvider<DocService> docService;

    private final ObjectProvider<AlarmTicketService> alarmService;

    private final MiningMetrics metrics;

    private final MiningAuditSink audit;

    private final Executor executor;

    private final ObjectMapper mapper = new ObjectMapper();

    public ReindexTrigger(MiningProperties properties, ReindexTaskRepository taskRepository,
                          RetrievalSampleRepository sampleRepository, DocumentRepository documentRepository,
                          ObjectProvider<DocService> docService, ObjectProvider<AlarmTicketService> alarmService,
                          MiningMetrics metrics, MiningAuditSink audit, Executor executor) {
        this.properties = properties;
        this.taskRepository = taskRepository;
        this.sampleRepository = sampleRepository;
        this.documentRepository = documentRepository;
        this.docService = docService;
        this.alarmService = alarmService;
        this.metrics = metrics;
        this.audit = audit;
        this.executor = executor;
    }

    /**
     * 评估并（可选）触发重索引。
     *
     * @param kbId     空间
     * @param operator 操作者（auto / 用户名）
     * @param manual   是否手动触发
     * @return status = DISABLED / SKIP / COOLDOWN / DUPLICATE / CREATED
     */
    public Map<String, Object> evaluate(String kbId, String operator, boolean manual) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("kbId", kbId);
        result.put("manual", manual);
        if (!properties.isEnabled() || !properties.isReindexEnabled()) {
            result.put("status", "DISABLED");
            result.put("message", "重索引开关已关闭（rag.mining.enabled / reindex-enabled）");
            return result;
        }
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime from = now.minusHours(properties.effectiveWindowHours());
        List<RetrievalSampleEntity> samples = windowSamples(kbId, from);
        int total = samples.size();
        int hard = 0;
        for (RetrievalSampleEntity s : samples) {
            if (s.getMiningLevel() != null && !s.getMiningLevel().isBlank()) {
                hard++;
            }
        }
        double badRate = total == 0 ? 0.0 : (double) hard / total;
        result.put("sampleCount", total);
        result.put("hardCases", hard);
        result.put("badRate", round(badRate));

        int minSamples = properties.effectiveReindexMinSamples();
        int minHard = properties.effectiveReindexMinHardCases();
        double threshold = properties.effectiveReindexBadRateThreshold();
        if (total < minSamples || hard < minHard || badRate < threshold) {
            result.put("status", "SKIP");
            result.put("message", "未达阈值：samples=" + total + "/" + minSamples + " hard=" + hard + "/" + minHard
                    + " badRate=" + round(badRate) + "/" + threshold);
            return result;
        }

        String fingerprint = fingerprint(kbId, from, now);
        result.put("fingerprint", fingerprint);
        Optional<ReindexTaskEntity> latest = taskRepository.findTopByKbIdOrderByTaskIdDesc(kbId);
        if (latest.isPresent() && latest.get().getCooldownUntil() != null
                && latest.get().getCooldownUntil().isAfter(now)) {
            result.put("status", "COOLDOWN");
            result.put("cooldownUntil", latest.get().getCooldownUntil().toString());
            result.put("message", "冷却期内，已有任务 " + latest.get().getTaskId());
            return result;
        }
        if (taskRepository.countActiveByFingerprint(kbId, fingerprint) > 0) {
            ReindexTaskEntity exists = taskRepository.findTopByKbIdOrderByTaskIdDesc(kbId).orElse(null);
            result.put("status", "DUPLICATE");
            result.put("message", "同窗口指纹任务已存在，幂等拦截");
            if (exists != null) {
                result.put("taskId", exists.getTaskId());
            }
            return result;
        }

        ReindexTaskEntity task = new ReindexTaskEntity();
        task.setKbId(kbId);
        task.setReason(manual ? "MANUAL" : "AUTO_BAD_RATE");
        task.setWindowFingerprint(fingerprint);
        task.setSampleSnapshot(snapshotJson(total, hard, badRate));
        task.setStatus(PENDING);
        task.setDocTotal(0);
        task.setDocDone(0);
        task.setOperator(operator == null ? "system" : operator);
        task.setCreateTime(now);
        task.setUpdateTime(now);
        taskRepository.save(task);

        metrics.onReindexTrigger(kbId, task.getReason());
        audit.onReindex(task.getTaskId(), kbId, task.getReason(), operator,
                "total=" + total + ",hard=" + hard + ",badRate=" + round(badRate) + ",fp=" + fingerprint);
        result.put("status", "CREATED");
        result.put("taskId", task.getTaskId());
        result.put("message", "重索引任务已创建");
        executor.execute(() -> execute(task.getTaskId()));
        return result;
    }

    /** 后台执行：逐篇重建，支持撤销与冷却写入。 */
    public void execute(Long taskId) {
        ReindexTaskEntity task = taskRepository.findByTaskId(taskId).orElse(null);
        if (task == null) {
            return;
        }
        long start = System.currentTimeMillis();
        if (taskRepository.markRunning(taskId, LocalDateTime.now()) == 0) {
            log.info("[Mining] 重索引任务非 PENDING，跳过 taskId={}", taskId);
            return;
        }
        String review = "SUCCESS";
        String detail;
        int done = 0;
        try {
            List<Long> docIds = documentRepository.findDocIdsByKbIdAndDeletedAtIsNull(task.getKbId());
            int maxDocs = properties.effectiveReindexMaxDocs();
            if (docIds.size() > maxDocs) {
                docIds = new ArrayList<>(docIds.subList(0, maxDocs));
            }
            taskRepository.updateProgress(taskId, docIds.size(), 0, LocalDateTime.now());
            DocService service = docService.getIfAvailable();
            if (service == null) {
                throw new IllegalStateException("DocService 不可用");
            }
            for (Long docId : docIds) {
                ReindexTaskEntity current = taskRepository.findByTaskId(taskId).orElse(null);
                if (current == null || CANCELLED.equals(current.getStatus())) {
                    review = CANCELLED;
                    break;
                }
                service.reindexDocument(docId);
                done++;
                taskRepository.updateProgress(taskId, docIds.size(), done, LocalDateTime.now());
            }
            detail = "重索引完成 docs=" + done + "/" + docIds.size();
        } catch (Exception e) {
            review = FAILED;
            detail = "重索引失败：" + e.getMessage();
            log.error("[Mining] 重索引失败 taskId={} err={}", taskId, e.getMessage(), e);
            alert(task.getKbId(), taskId, detail);
        }
        LocalDateTime cooldown = LocalDateTime.now().plusHours(properties.effectiveReindexCooldownHours());
        taskRepository.finish(taskId, review, detail, done, cooldown, LocalDateTime.now());
        metrics.onReindexDuration(System.currentTimeMillis() - start);
        audit.onReindex(taskId, task.getKbId(), "FINISH_" + review, task.getOperator(),
                "done=" + done + ",detail=" + detail);
    }

    /** 手动撤销（终态 CANCELLED，冷却置为当前时间，允许人工重新触发）。 */
    public Map<String, Object> cancel(Long taskId, String kbId, String operator, String reason) {
        ReindexTaskEntity task = taskRepository.findByTaskId(taskId)
                .orElseThrow(() -> new IllegalArgumentException("任务不存在：" + taskId));
        if (kbId != null && !kbId.equals(task.getKbId())) {
            throw new com.rag.kb.pipeline.KbAccessDeniedException("任务不属于当前知识库空间");
        }
        int updated = taskRepository.cancel(taskId, "手动撤销：" + (reason == null ? "" : reason),
                LocalDateTime.now(), LocalDateTime.now());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("taskId", taskId);
        result.put("canceled", updated > 0);
        result.put("status", updated > 0 ? CANCELLED : task.getStatus());
        audit.onReindex(taskId, task.getKbId(), "CANCEL", operator, "reason=" + reason);
        return result;
    }

    /** 任务列表（轻量视图）。 */
    public List<Map<String, Object>> tasks(String kbId, int limit) {
        List<ReindexTaskEntity> rows = kbId == null || kbId.isBlank()
                ? taskRepository.findByStatusOrderByTaskIdAsc(PENDING)
                : taskRepository.findByKbIdOrderByTaskIdDesc(kbId);
        List<Map<String, Object>> list = new ArrayList<>();
        int max = Math.max(1, Math.min(200, limit));
        for (ReindexTaskEntity t : rows) {
            if (list.size() >= max) {
                break;
            }
            list.add(view(t));
        }
        return list;
    }

    private Map<String, Object> view(ReindexTaskEntity t) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("taskId", t.getTaskId());
        map.put("kbId", t.getKbId());
        map.put("reason", t.getReason());
        map.put("status", t.getStatus());
        map.put("docTotal", t.getDocTotal());
        map.put("docDone", t.getDocDone());
        map.put("detail", t.getDetail());
        map.put("operator", t.getOperator());
        map.put("fingerprint", t.getWindowFingerprint());
        map.put("cooldownUntil", t.getCooldownUntil() == null ? null : t.getCooldownUntil().toString());
        map.put("createTime", t.getCreateTime() == null ? null : t.getCreateTime().toString());
        map.put("updateTime", t.getUpdateTime() == null ? null : t.getUpdateTime().toString());
        return map;
    }

    private List<RetrievalSampleEntity> windowSamples(String kbId, LocalDateTime from) {
        List<RetrievalSampleEntity> samples =
                sampleRepository.findByKbIdAndCreatedAtGreaterThanEqualOrderBySampleIdAsc(kbId, from);
        int max = properties.effectiveMaxSamples();
        return samples.size() > max ? samples.subList(0, max) : samples;
    }

    private String fingerprint(String kbId, LocalDateTime from, LocalDateTime now) {
        long hours = Math.max(1, properties.effectiveWindowHours());
        long bucket = now.toEpochSecond(ZoneOffset.UTC) / (hours * 3600);
        String raw = kbId + "#" + hours + "#" + bucket;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(raw.getBytes(StandardCharsets.UTF_8))).substring(0, 32);
        } catch (Exception e) {
            return Integer.toHexString(raw.hashCode());
        }
    }

    private String snapshotJson(int total, int hard, double badRate) {
        try {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("sampleCount", total);
            map.put("hardCases", hard);
            map.put("badRate", round(badRate));
            map.put("windowHours", properties.effectiveWindowHours());
            return mapper.writeValueAsString(map);
        } catch (Exception e) {
            return "{}";
        }
    }

    private void alert(String kbId, Long taskId, String detail) {
        try {
            AlarmTicketService service = alarmService == null ? null : alarmService.getIfAvailable();
            if (service == null) {
                return;
            }
            LocalDateTime now = LocalDateTime.now();
            MetricSnapshot snapshot = new MetricSnapshot();
            snapshot.setKbId(kbId);
            snapshot.setFrom(now.minusHours(properties.effectiveWindowHours()));
            snapshot.setTo(now);
            snapshot.setSampleCount(0);
            RuleFinding finding = new RuleFinding("MINING_REINDEX_FAILED", RootCauseType.UNKNOWN, kbId,
                    null, null, null, 1.0, 1.0, detail, List.of(), "mining-" + taskId);
            service.createOrMerge(finding, snapshot, "mining-" + taskId);
        } catch (Exception e) {
            log.warn("[Mining] 告警开单失败（已忽略） taskId={} err={}", taskId, e.getMessage());
        }
    }

    private static double round(double value) {
        return Math.round(value * 10000d) / 10000d;
    }
}
