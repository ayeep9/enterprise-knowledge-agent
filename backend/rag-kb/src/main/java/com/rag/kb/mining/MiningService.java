package com.rag.kb.mining;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.kb.entity.AnnotationScoreEntity;
import com.rag.kb.entity.RetrievalSampleEntity;
import com.rag.kb.repository.AnnotationScoreRepository;
import com.rag.kb.repository.RetrievalSampleRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ============================================================================
 * 挖掘编排服务 MiningService（P29 交付物 1–4 编排 + 定时调度）
 * ----------------------------------------------------------------------------
 * 离线批处理：清洗 → 难例分级 → 标签回写 → 报表；导出与重索引由本服务串起。
 * 在线链路不引用本类，全部在 miningExecutor 单线程执行，异常只审计/告警。
 * 调度周期 60s 轮询，是否真正执行由 Nacos 的 interval/enabled 决定（热生效）。
 * ============================================================================
 */
@Slf4j
public class MiningService {

    private final MiningProperties properties;

    private final RetrievalSampleRepository sampleRepository;

    private final AnnotationScoreRepository scoreRepository;

    private final RetrievalSampleCleaner cleaner;

    private final HardCaseMiner miner;

    private final DatasetExporter exporter;

    private final ReindexTrigger reindexTrigger;

    private final MiningMetrics metrics;

    private final MiningAuditSink audit;

    private final Executor executor;

    private final AtomicLong lastAutoRun = new AtomicLong(0L);

    public MiningService(MiningProperties properties, RetrievalSampleRepository sampleRepository,
                         AnnotationScoreRepository scoreRepository, RetrievalSampleCleaner cleaner,
                         HardCaseMiner miner, DatasetExporter exporter, ReindexTrigger reindexTrigger,
                         MiningMetrics metrics, MiningAuditSink audit, Executor executor) {
        this.properties = properties;
        this.sampleRepository = sampleRepository;
        this.scoreRepository = scoreRepository;
        this.cleaner = cleaner;
        this.miner = miner;
        this.exporter = exporter;
        this.reindexTrigger = reindexTrigger;
        this.metrics = metrics;
        this.audit = audit;
        this.executor = executor;
    }

    // ------------------------------------------------------------ 定时任务

    /** 每 60s 轮询一次，实际间隔由 rag.mining.auto-mine-interval-minutes 动态决定。 */
    @Scheduled(fixedDelay = 60000, initialDelay = 60000)
    public void tick() {
        try {
            if (!properties.isEnabled() || !properties.isAutoMineEnabled()) {
                return;
            }
            long now = System.currentTimeMillis();
            long interval = properties.effectiveAutoMineIntervalMinutes() * 60000L;
            long last = lastAutoRun.get();
            if (last > 0 && now - last < interval) {
                return;
            }
            if (!lastAutoRun.compareAndSet(last, now)) {
                return;
            }
            List<String> kbIds = sampleRepository.findDistinctKbIds();
            for (String kbId : kbIds) {
                executor.execute(() -> {
                    try {
                        runMining(kbId, "auto");
                        reindexTrigger.evaluate(kbId, "auto", false);
                    } catch (Exception e) {
                        log.warn("[Mining] 自动挖掘失败 kbId={} err={}", kbId, e.getMessage());
                    }
                });
            }
        } catch (Exception e) {
            log.warn("[Mining] 调度异常（不影响在线） err={}", e.getMessage());
        }
    }

    // ------------------------------------------------------------ 挖掘

    /**
     * 异步提交一次挖掘（管理接口用，立即返回，避免长任务占用请求线程）。
     *
     * @param kbId     空间
     * @param operator 操作者
     * @return 受理结果
     */
    public Map<String, Object> submitMining(String kbId, String operator) {
        Map<String, Object> accepted = new LinkedHashMap<>();
        accepted.put("kbId", kbId);
        if (!properties.isEnabled()) {
            accepted.put("status", "DISABLED");
            return accepted;
        }
        accepted.put("status", "RUNNING");
        accepted.put("submittedAt", LocalDateTime.now().toString());
        executor.execute(() -> {
            try {
                runMining(kbId, operator);
            } catch (Exception e) {
                log.warn("[Mining] 手动挖掘失败 kbId={} err={}", kbId, e.getMessage());
            }
        });
        return accepted;
    }

    /**
     * 执行一次挖掘并回写标签（幂等：窗口内样本标签全量重算）。
     *
     * @param kbId     空间
     * @param operator 操作者
     * @return 摘要
     */
    public Map<String, Object> runMining(String kbId, String operator) {
        if (!properties.isEnabled()) {
            return Map.of("enabled", false, "kbId", kbId);
        }
        long start = System.currentTimeMillis();
        LocalDateTime to = LocalDateTime.now();
        LocalDateTime from = to.minusHours(properties.effectiveWindowHours());
        List<RetrievalSampleEntity> samples = windowSamples(kbId, from);
        RetrievalSampleCleaner.CleanResult cleaned = cleaner.clean(samples);
        Map<Long, List<AnnotationScoreEntity>> scores = loadScores(cleaned.samples());
        HardCaseMiner.MiningResult result = miner.mine(kbId, cleaned.samples(), scores);

        Map<Long, HardCaseMiner.MinedCase> byId = new HashMap<>();
        result.cases().forEach(c -> byId.put(c.sampleId(), c));
        List<RetrievalSampleEntity> touched = new ArrayList<>();
        for (RetrievalSampleCleaner.CleanedSample cs : cleaned.samples()) {
            RetrievalSampleEntity sample = cs.sample();
            HardCaseMiner.MinedCase mined = byId.get(sample.getSampleId());
            if (mined == null) {
                sample.setMiningLabel(null);
                sample.setMiningLevel(null);
            } else {
                sample.setMiningLabel(String.join(",", mined.labels()));
                sample.setMiningLevel(mined.level());
            }
            touched.add(sample);
        }
        if (!touched.isEmpty()) {
            sampleRepository.saveAll(touched);
        }
        result.byType().forEach((type, count) -> metrics.onMined(type, kbId, count));
        metrics.onMiningDuration(System.currentTimeMillis() - start);
        audit.onMining(kbId, operator, cleaned.total(), result.hardCases(),
                "kept=" + cleaned.kept() + ",dup=" + cleaned.duplicate() + ",lowQuality=" + cleaned.lowQuality()
                        + ",byType=" + result.byType() + ",byLevel=" + result.byLevel());
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("kbId", kbId);
        summary.put("windowHours", properties.effectiveWindowHours());
        summary.put("from", from.toString());
        summary.put("to", to.toString());
        summary.put("totalSamples", cleaned.total());
        summary.put("kept", cleaned.kept());
        summary.put("hardCases", result.hardCases());
        summary.put("byType", result.byType());
        summary.put("byLevel", result.byLevel());
        summary.put("durationMs", System.currentTimeMillis() - start);
        return summary;
    }

    /**
     * 难例分布报表（只读，不落标签）。
     *
     * @param kbId 空间
     * @return 报表
     */
    public Map<String, Object> report(String kbId) {
        LocalDateTime to = LocalDateTime.now();
        LocalDateTime from = to.minusHours(properties.effectiveWindowHours());
        List<RetrievalSampleEntity> samples = windowSamples(kbId, from);
        RetrievalSampleCleaner.CleanResult cleaned = cleaner.clean(samples);
        HardCaseMiner.MiningResult result = miner.mine(kbId, cleaned.samples(), loadScores(cleaned.samples()));
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("kbId", kbId);
        map.put("miningEnabled", properties.isEnabled());
        map.put("reindexEnabled", properties.isReindexEnabled());
        map.put("exportEnabled", properties.isExportEnabled());
        map.put("windowHours", properties.effectiveWindowHours());
        map.put("from", from.toString());
        map.put("to", to.toString());
        map.put("clean", Map.of(
                "total", cleaned.total(), "kept", cleaned.kept(), "duplicate", cleaned.duplicate(),
                "emptyQuery", cleaned.emptyQuery(), "tooShort", cleaned.tooShort(), "tooLong", cleaned.tooLong(),
                "lowQuality", cleaned.lowQuality(), "duplicateChunks", cleaned.duplicateChunks()));
        map.put("totalSamples", result.total());
        map.put("hardCases", result.hardCases());
        map.put("hardRate", result.total() == 0 ? 0.0
                : Math.round(result.hardCases() * 10000.0 / result.total()) / 10000.0);
        map.put("byType", result.byType());
        map.put("byLevel", result.byLevel());
        List<Map<String, Object>> cases = new ArrayList<>();
        result.cases().stream().limit(100).forEach(c -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("sampleId", c.sampleId());
            item.put("query", c.query());
            item.put("labels", c.labels());
            item.put("level", c.level());
            item.put("rules", c.rules());
            cases.add(item);
        });
        map.put("cases", cases);
        map.put("recentTasks", reindexTrigger.tasks(kbId, 10));
        map.put("thresholds", Map.of(
                "lowScore", properties.effectiveLowScoreThreshold(),
                "minRecallChunks", properties.effectiveMinRecallChunks(),
                "abDivergenceDelta", properties.effectiveAbDivergenceDelta(),
                "abMinGroupSize", properties.effectiveAbMinGroupSize(),
                "reindexBadRate", properties.effectiveReindexBadRateThreshold(),
                "reindexMinHardCases", properties.effectiveReindexMinHardCases(),
                "reindexCooldownHours", properties.effectiveReindexCooldownHours()));
        map.put("metrics", metrics.snapshot());
        return map;
    }

    /**
     * 导出难例样本（SFT JSONL / CSV 清单）。
     *
     * @param kbId     空间
     * @param format   jsonl / csv
     * @param operator 操作者
     * @return 导出结果
     */
    public DatasetExporter.ExportResult export(String kbId, String format, String operator) {
        if (!properties.isEnabled() || !properties.isExportEnabled()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "数据集导出已关闭（rag.mining.export-enabled）");
        }
        long start = System.currentTimeMillis();
        LocalDateTime from = LocalDateTime.now().minusHours(properties.effectiveWindowHours());
        List<RetrievalSampleEntity> samples;
        if ("__all__".equalsIgnoreCase(kbId)) {
            samples = new ArrayList<>();
            for (String space : sampleRepository.findDistinctKbIds()) {
                samples.addAll(windowSamples(space, from));
            }
        } else {
            samples = windowSamples(kbId, from);
        }
        List<RetrievalSampleEntity> labeled = new ArrayList<>();
        for (RetrievalSampleEntity s : samples) {
            if (s.getMiningLevel() != null && !s.getMiningLevel().isBlank()) {
                labeled.add(s);
            }
        }
        List<RetrievalSampleEntity> source = labeled.isEmpty() ? samples : labeled;
        DatasetExporter.ExportResult result = exporter.export(kbId, source, format);
        metrics.onExport(result.format(), kbId, result.rows());
        metrics.onExportDuration(System.currentTimeMillis() - start);
        audit.onExport(kbId, result.batchId(), result.format(), result.rows(), result.sha256(), operator);
        return result;
    }

    /** 手动触发重索引（幂等判定在 ReindexTrigger）。 */
    public Map<String, Object> triggerReindex(String kbId, String operator) {
        return reindexTrigger.evaluate(kbId, operator, true);
    }

    /** 撤销重索引任务。 */
    public Map<String, Object> cancelReindex(Long taskId, String kbId, String operator, String reason) {
        return reindexTrigger.cancel(taskId, kbId, operator, reason);
    }

    /** 任务列表。 */
    public List<Map<String, Object>> reindexTasks(String kbId, int limit) {
        return reindexTrigger.tasks(kbId, limit);
    }

    private List<RetrievalSampleEntity> windowSamples(String kbId, LocalDateTime from) {
        List<RetrievalSampleEntity> samples =
                sampleRepository.findByKbIdAndCreatedAtGreaterThanEqualOrderBySampleIdAsc(kbId, from);
        int max = properties.effectiveMaxSamples();
        return samples.size() > max ? new ArrayList<>(samples.subList(0, max)) : samples;
    }

    private Map<Long, List<AnnotationScoreEntity>> loadScores(List<RetrievalSampleCleaner.CleanedSample> samples) {
        Map<Long, List<AnnotationScoreEntity>> map = new HashMap<>();
        if (samples.isEmpty()) {
            return map;
        }
        List<Long> ids = samples.stream().map(c -> c.sample().getSampleId()).filter(java.util.Objects::nonNull)
                .toList();
        if (ids.isEmpty()) {
            return map;
        }
        for (AnnotationScoreEntity score : scoreRepository.findBySampleIdInOrderBySampleIdAsc(ids)) {
            map.computeIfAbsent(score.getSampleId(), k -> new ArrayList<>()).add(score);
        }
        return map;
    }
}
