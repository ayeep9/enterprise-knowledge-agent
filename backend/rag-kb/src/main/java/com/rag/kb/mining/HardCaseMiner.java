package com.rag.kb.mining;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.kb.entity.AnnotationScoreEntity;
import com.rag.kb.entity.RetrievalSampleEntity;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * ============================================================================
 * 难例挖掘分级器 HardCaseMiner（P29 交付物 2）
 * ----------------------------------------------------------------------------
 * 四类标签全部由既有数据自动计算，不新增采集通道：
 *   ZERO_RECALL   零召回/召回不足：原始召回片数 < min-recall-chunks 或 topN=0；
 *   LOW_SCORE     人工打分低分：三维均分 < low-score-threshold 或坏样本标记；
 *   HALLUCINATION 幻觉/文档错误：feedback_type 或 bad_type 命中 HALLUCINATION/DOC_ERROR；
 *   AB_DIVERGENCE A/B 分组显著分化：组间均分差 ≥ delta 且各组样本数达标，标记最差组。
 * 同一样本可命中多标签；每条命中都带可追溯规则文本（写入审计/报表）。
 * 等级：CRITICAL=命中幻觉或 ≥3 标签；HIGH=命中零召回或 2 标签；MEDIUM=单标签。
 * ============================================================================
 */
@Slf4j
public class HardCaseMiner {

    /** 标签常量。 */
    public static final String ZERO_RECALL = "ZERO_RECALL";
    public static final String LOW_SCORE = "LOW_SCORE";
    public static final String HALLUCINATION = "HALLUCINATION";
    public static final String AB_DIVERGENCE = "AB_DIVERGENCE";

    /** 等级常量。 */
    public static final String LEVEL_CRITICAL = "CRITICAL";
    public static final String LEVEL_HIGH = "HIGH";
    public static final String LEVEL_MEDIUM = "MEDIUM";

    /** 全部标签（报表固定顺序）。 */
    public static final List<String> TYPES = List.of(ZERO_RECALL, LOW_SCORE, HALLUCINATION, AB_DIVERGENCE);

    private final ObjectMapper mapper;

    private final MiningProperties properties;

    public HardCaseMiner(ObjectMapper mapper, MiningProperties properties) {
        this.mapper = mapper;
        this.properties = properties;
    }

    /** 单个难例：标签集合 + 等级 + 命中规则（可追溯）。 */
    public record MinedCase(Long sampleId, String kbId, String query, Set<String> labels, String level,
                            List<String> rules) {
    }

    /** 挖掘结果。 */
    public record MiningResult(int total, int hardCases, Map<String, Integer> byType, Map<String, Integer> byLevel,
                               List<MinedCase> cases) {
    }

    /**
     * 挖掘一批已清洗样本。
     *
     * @param kbId      空间
     * @param cleaned   清洗结果
     * @param scoreMap  样本 ID → 打分明细（可空）
     * @return 挖掘结果
     */
    public MiningResult mine(String kbId, List<RetrievalSampleCleaner.CleanedSample> cleaned,
                             Map<Long, List<AnnotationScoreEntity>> scoreMap) {
        Map<Long, Set<String>> labels = new LinkedHashMap<>();
        Map<Long, List<String>> rules = new LinkedHashMap<>();
        Map<Long, RetrievalSampleEntity> byId = new LinkedHashMap<>();
        Map<Long, Integer> recallCounts = new LinkedHashMap<>();
        for (RetrievalSampleCleaner.CleanedSample cs : cleaned) {
            RetrievalSampleEntity s = cs.sample();
            byId.put(s.getSampleId(), s);
            labels.put(s.getSampleId(), new LinkedHashSet<>());
            rules.put(s.getSampleId(), new ArrayList<>());
            int recall = SampleJson.recallChunkCount(mapper, s.getRecallJson());
            recallCounts.put(s.getSampleId(), recall);

            // ---- 规则 1：零召回/召回不足 ----
            int fusedCount = SampleJson.parseFused(mapper, s.getFusedJson()).size();
            int minRecall = properties.effectiveMinRecallChunks();
            boolean zero = recall < minRecall || fusedCount == 0
                    || (s.getHitCount() != null && s.getHitCount() <= 0);
            if (zero) {
                labels.get(s.getSampleId()).add(ZERO_RECALL);
                rules.get(s.getSampleId()).add(ZERO_RECALL + ":recall=" + recall + ",fused=" + fusedCount
                        + ",threshold=" + minRecall);
            }

            // ---- 规则 2/3：打分低分 / 幻觉负反馈 ----
            List<AnnotationScoreEntity> scores = scoreMap == null ? null : scoreMap.get(s.getSampleId());
            if (scores != null && !scores.isEmpty()) {
                double avg = scores.stream().mapToDouble(HardCaseMiner::meanScore).average().orElse(5.0);
                if (avg < properties.effectiveLowScoreThreshold()) {
                    labels.get(s.getSampleId()).add(LOW_SCORE);
                    rules.get(s.getSampleId()).add(LOW_SCORE + ":avgScore=" + round(avg)
                            + ",threshold=" + properties.effectiveLowScoreThreshold());
                }
                boolean badHallucination = scores.stream().anyMatch(sc -> "HALLUCINATION".equalsIgnoreCase(sc.getBadType()));
                boolean badOther = scores.stream().anyMatch(sc -> Boolean.TRUE.equals(sc.getBadSample())
                        && !"HALLUCINATION".equalsIgnoreCase(sc.getBadType()));
                if (badHallucination) {
                    labels.get(s.getSampleId()).add(HALLUCINATION);
                    rules.get(s.getSampleId()).add(HALLUCINATION + ":badType=HALLUCINATION");
                } else if (badOther) {
                    labels.get(s.getSampleId()).add(LOW_SCORE);
                    rules.get(s.getSampleId()).add(LOW_SCORE + ":badSample=true");
                }
            }
            String feedback = s.getFeedbackType() == null ? "" : s.getFeedbackType().toUpperCase(Locale.ROOT);
            if ("HALLUCINATION".equals(feedback) || "DOC_ERROR".equals(feedback)) {
                labels.get(s.getSampleId()).add(HALLUCINATION);
                rules.get(s.getSampleId()).add(HALLUCINATION + ":feedback=" + feedback);
            } else if ("IRRELEVANT".equals(feedback) || "INCOMPLETE".equals(feedback)) {
                labels.get(s.getSampleId()).add(LOW_SCORE);
                rules.get(s.getSampleId()).add(LOW_SCORE + ":feedback=" + feedback);
            }
        }

        // ---- 规则 4：A/B 分组分化（组间均分差 ≥ delta） ----
        applyAbDivergence(kbId, cleaned, scoreMap, labels, rules);

        Map<String, Integer> byType = new LinkedHashMap<>();
        for (String type : TYPES) {
            byType.put(type, 0);
        }
        Map<String, Integer> byLevel = new LinkedHashMap<>();
        byLevel.put(LEVEL_CRITICAL, 0);
        byLevel.put(LEVEL_HIGH, 0);
        byLevel.put(LEVEL_MEDIUM, 0);
        List<MinedCase> cases = new ArrayList<>();
        for (Map.Entry<Long, Set<String>> e : labels.entrySet()) {
            if (e.getValue().isEmpty()) {
                continue;
            }
            RetrievalSampleEntity s = byId.get(e.getKey());
            String level = levelOf(e.getValue());
            byLevel.merge(level, 1, Integer::sum);
            for (String label : e.getValue()) {
                byType.merge(label, 1, Integer::sum);
            }
            cases.add(new MinedCase(e.getKey(), kbId, s == null ? null : s.getQueryText(),
                    new LinkedHashSet<>(e.getValue()), level, new ArrayList<>(rules.get(e.getKey()))));
        }
        cases.sort(Comparator.comparing(MinedCase::sampleId));
        log.info("[Mining] 挖掘完成 kbId={} total={} hardCases={} byType={} byLevel={}",
                kbId, cleaned.size(), cases.size(), byType, byLevel);
        return new MiningResult(cleaned.size(), cases.size(), byType, byLevel, cases);
    }

    private void applyAbDivergence(String kbId, List<RetrievalSampleCleaner.CleanedSample> cleaned,
                                   Map<Long, List<AnnotationScoreEntity>> scoreMap,
                                   Map<Long, Set<String>> labels, Map<Long, List<String>> rules) {
        Map<String, List<RetrievalSampleCleaner.CleanedSample>> groups = new LinkedHashMap<>();
        for (RetrievalSampleCleaner.CleanedSample cs : cleaned) {
            String exp = cs.sample().getExpId() == null ? "baseline" : cs.sample().getExpId();
            String ver = cs.sample().getVersion() == null ? "baseline" : cs.sample().getVersion();
            groups.computeIfAbsent(exp + "@" + ver, k -> new ArrayList<>()).add(cs);
        }
        if (groups.size() < 2) {
            return;
        }
        int minGroup = properties.effectiveAbMinGroupSize();
        Map<String, Double> avg = new LinkedHashMap<>();
        for (Map.Entry<String, List<RetrievalSampleCleaner.CleanedSample>> e : groups.entrySet()) {
            if (e.getValue().size() < minGroup) {
                continue;
            }
            double sum = 0.0;
            for (RetrievalSampleCleaner.CleanedSample cs : e.getValue()) {
                List<AnnotationScoreEntity> scores = scoreMap == null ? null : scoreMap.get(cs.sample().getSampleId());
                if (scores != null && !scores.isEmpty()) {
                    sum += scores.stream().mapToDouble(HardCaseMiner::meanScore).average().orElse(3.0);
                } else {
                    int hits = cs.sample().getHitCount() == null ? 0 : cs.sample().getHitCount();
                    sum += hits > 0 ? 5.0 : 1.0;
                }
            }
            avg.put(e.getKey(), sum / e.getValue().size());
        }
        if (avg.size() < 2) {
            return;
        }
        double max = avg.values().stream().mapToDouble(Double::doubleValue).max().orElse(5.0);
        double min = avg.values().stream().mapToDouble(Double::doubleValue).min().orElse(1.0);
        double delta = properties.effectiveAbDelta();
        if (max - min < delta) {
            return;
        }
        String worst = avg.entrySet().stream().min(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
        if (worst == null) {
            return;
        }
        for (RetrievalSampleCleaner.CleanedSample cs : groups.get(worst)) {
            Long id = cs.sample().getSampleId();
            labels.get(id).add(AB_DIVERGENCE);
            rules.get(id).add(AB_DIVERGENCE + ":group=" + worst + ",avg=" + round(avg.get(worst))
                    + ",best=" + round(max) + ",delta=" + round(max - min));
        }
        log.info("[Mining] A/B 分化命中 kbId={} worst={} avg={} best={} delta={}",
                kbId, worst, round(avg.get(worst)), round(max), round(max - min));
    }

    /** 等级判定。 */
    static String levelOf(Set<String> labels) {
        if (labels.contains(HALLUCINATION) || labels.size() >= 3) {
            return LEVEL_CRITICAL;
        }
        if (labels.contains(ZERO_RECALL) || labels.size() >= 2) {
            return LEVEL_HIGH;
        }
        return LEVEL_MEDIUM;
    }

    private static double meanScore(AnnotationScoreEntity s) {
        int r = s.getRecallScore() == null ? 3 : s.getRecallScore();
        int p = s.getPrecisionScore() == null ? 3 : s.getPrecisionScore();
        int u = s.getUsefulnessScore() == null ? 3 : s.getUsefulnessScore();
        return (r + p + u) / 3.0;
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
