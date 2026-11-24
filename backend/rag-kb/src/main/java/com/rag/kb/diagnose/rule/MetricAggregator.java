package com.rag.kb.diagnose.rule;

import com.rag.kb.diagnose.config.DiagnoseProperties;
import com.rag.kb.entity.AnnotationScoreEntity;
import com.rag.kb.entity.RetrievalSampleEntity;
import com.rag.kb.repository.AnnotationScoreRepository;
import com.rag.kb.repository.RetrievalSampleRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 诊断指标聚合 MetricAggregator（P25 交付物 2）
 * ----------------------------------------------------------------------------
 * 只读 rag_retrieval_sample + rag_annotation_score（复用 P23/P24 存量数据），
 * 不重复查询检索分片、不访问 Milvus/BM25 主链路：
 *   1. 按时间窗加载样本（按 sampleId 倒序截取 max-samples 条，防大表拖垮）；
 *   2. 按 空间 × expId/version × strategySig 分组；
 *   3. 计算召回/负反馈/缓存/耗时/空召回/有用性指标（口径见 GroupMetric）。
 * 全程无写操作，异常只影响本轮诊断（由引擎捕获）。
 * ============================================================================
 */
@Slf4j
@Component
public class MetricAggregator {

    private final RetrievalSampleRepository sampleRepository;

    private final AnnotationScoreRepository scoreRepository;

    private final DiagnoseProperties properties;

    public MetricAggregator(RetrievalSampleRepository sampleRepository,
                            AnnotationScoreRepository scoreRepository,
                            DiagnoseProperties properties) {
        this.sampleRepository = sampleRepository;
        this.scoreRepository = scoreRepository;
        this.properties = properties;
    }

    /**
     * 聚合时间窗内全部空间。
     *
     * @param from    窗口起点（含）
     * @param to      窗口终点（含）
     * @param onlyKb  只聚合指定空间（null=全部）
     * @return 每个空间一个快照
     */
    public List<MetricSnapshot> aggregate(LocalDateTime from, LocalDateTime to, String onlyKb) {
        List<RetrievalSampleEntity> rows = sampleRepository.findByCreatedAtGreaterThanEqualOrderBySampleIdAsc(from);
        List<RetrievalSampleEntity> filtered = new ArrayList<>();
        for (RetrievalSampleEntity s : rows) {
            if (s.getCreatedAt() != null && s.getCreatedAt().isAfter(to)) {
                continue;
            }
            if (onlyKb != null && !onlyKb.isBlank() && !onlyKb.equals(s.getKbId())) {
                continue;
            }
            if (s.getKbId() == null || s.getKbId().isBlank()) {
                continue;
            }
            filtered.add(s);
        }
        int max = properties.effectiveMaxSamples();
        if (filtered.size() > max) {
            filtered = new ArrayList<>(filtered.subList(filtered.size() - max, filtered.size()));
            log.info("[Diagnose] 样本数超过上限 {}，仅统计最近 {} 条", max, max);
        }
        Map<String, List<RetrievalSampleEntity>> byKb = new LinkedHashMap<>();
        for (RetrievalSampleEntity s : filtered) {
            byKb.computeIfAbsent(s.getKbId(), k -> new ArrayList<>()).add(s);
        }
        List<MetricSnapshot> snapshots = new ArrayList<>();
        for (Map.Entry<String, List<RetrievalSampleEntity>> e : byKb.entrySet()) {
            snapshots.add(build(e.getKey(), e.getValue(), from, to));
        }
        return snapshots;
    }

    private MetricSnapshot build(String kbId, List<RetrievalSampleEntity> samples,
                                 LocalDateTime from, LocalDateTime to) {
        Map<Long, List<Integer>> usefulness = loadUsefulness(samples);
        MetricSnapshot snapshot = new MetricSnapshot();
        snapshot.setKbId(kbId);
        snapshot.setFrom(from);
        snapshot.setTo(to);
        snapshot.setSampleCount(samples.size());
        snapshot.setOverall(metric(kbId, null, null, null, samples, usefulness));

        Map<String, List<RetrievalSampleEntity>> groups = new LinkedHashMap<>();
        for (RetrievalSampleEntity s : samples) {
            String key = safe(s.getExpId()) + "|" + safe(s.getVersion()) + "|" + safe(s.getStrategySig());
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(s);
        }
        List<GroupMetric> list = new ArrayList<>();
        for (List<RetrievalSampleEntity> groupSamples : groups.values()) {
            RetrievalSampleEntity first = groupSamples.get(0);
            list.add(metric(kbId, first.getExpId(), first.getVersion(), first.getStrategySig(),
                    groupSamples, usefulness));
        }
        snapshot.setGroups(list);
        return snapshot;
    }

    private GroupMetric metric(String kbId, String expId, String version, String strategySig,
                               List<RetrievalSampleEntity> samples, Map<Long, List<Integer>> usefulness) {
        GroupMetric g = new GroupMetric();
        g.setKbId(kbId);
        g.setExpId(expId);
        g.setVersion(version);
        g.setStrategySig(strategySig);
        g.setSampleCount(samples.size());
        int lowRecall = 0;
        int negFeedback = 0;
        int cacheHit = 0;
        int timeout = 0;
        int empty = 0;
        long hits = 0;
        List<Long> latencies = new ArrayList<>();
        double scoreSum = 0;
        int scoreCount = 0;
        List<RetrievalSampleEntity> recent = new ArrayList<>(samples);
        recent.sort((a, b) -> Long.compare(
                b.getSampleId() == null ? 0 : b.getSampleId(), a.getSampleId() == null ? 0 : a.getSampleId()));
        for (RetrievalSampleEntity s : samples) {
            int hit = s.getHitCount() == null ? 0 : s.getHitCount();
            hits += hit;
            if (hit <= properties.getRecallMinHits()) {
                lowRecall++;
            }
            if (hit == 0) {
                empty++;
            }
            if (s.getSource() != null && "USER_FEEDBACK".equalsIgnoreCase(s.getSource())
                    && s.getFeedbackType() != null && !s.getFeedbackType().isBlank()) {
                negFeedback++;
            }
            if ("HIT_L1".equalsIgnoreCase(s.getCacheStatus()) || "HIT_L2".equalsIgnoreCase(s.getCacheStatus())) {
                cacheHit++;
            }
            long latency = s.getLatencyMs() == null ? 0 : s.getLatencyMs();
            latencies.add(latency);
            if (latency >= properties.getTimeoutMs()) {
                timeout++;
            }
            List<Integer> scores = usefulness.get(s.getSampleId());
            if (scores != null) {
                for (Integer v : scores) {
                    if (v != null) {
                        scoreSum += v;
                        scoreCount++;
                    }
                }
            }
        }
        int n = Math.max(1, samples.size());
        g.setAvgHits((double) hits / n);
        g.setLowRecallRatio((double) lowRecall / n);
        g.setNegFeedbackRatio((double) negFeedback / n);
        g.setCacheHitRate((double) cacheHit / n);
        g.setTimeoutRatio((double) timeout / n);
        g.setEmptyRecallRatio((double) empty / n);
        g.setAvgUsefulness(scoreCount == 0 ? -1.0 : scoreSum / scoreCount);
        g.setP95LatencyMs(p95(latencies));
        List<Long> ids = new ArrayList<>();
        for (RetrievalSampleEntity s : recent) {
            if (s.getSampleId() != null && ids.size() < 5) {
                ids.add(s.getSampleId());
            }
        }
        g.setTopSampleIds(ids);
        g.setTopTraceId(recent.isEmpty() ? null : recent.get(0).getTraceId());
        return g;
    }

    private Map<Long, List<Integer>> loadUsefulness(List<RetrievalSampleEntity> samples) {
        List<Long> ids = new ArrayList<>();
        for (RetrievalSampleEntity s : samples) {
            if (s.getSampleId() != null && ids.size() < 2000) {
                ids.add(s.getSampleId());
            }
        }
        Map<Long, List<Integer>> map = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return map;
        }
        try {
            for (AnnotationScoreEntity score : scoreRepository.findBySampleIdInOrderBySampleIdAsc(ids)) {
                if (score.getSampleId() != null && score.getUsefulnessScore() != null) {
                    map.computeIfAbsent(score.getSampleId(), k -> new ArrayList<>()).add(score.getUsefulnessScore());
                }
            }
        } catch (Exception e) {
            log.warn("[Diagnose] 加载标注打分失败（有用性指标降级为 -1） err={}", e.getMessage());
        }
        return map;
    }

    private long p95(List<Long> values) {
        if (values.isEmpty()) {
            return 0L;
        }
        List<Long> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int idx = (int) Math.ceil(sorted.size() * 0.95) - 1;
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, idx)));
    }

    private String safe(String s) {
        return s == null ? "" : s;
    }
}
