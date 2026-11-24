package com.rag.kb.diagnose.rule;

import com.rag.kb.diagnose.config.DiagnoseProperties;
import com.rag.kb.entity.AnnotationScoreEntity;
import com.rag.kb.entity.RetrievalSampleEntity;
import com.rag.kb.repository.AnnotationScoreRepository;
import com.rag.kb.repository.RetrievalSampleRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

/**
 * 指标聚合单测（P25 交付物 2）：口径、分组、样本截断、有用性均值。
 */
class MetricAggregatorTest {

    private RetrievalSampleRepository sampleRepository;

    private AnnotationScoreRepository scoreRepository;

    private DiagnoseProperties properties;

    private MetricAggregator aggregator;

    @BeforeEach
    void setUp() {
        sampleRepository = Mockito.mock(RetrievalSampleRepository.class);
        scoreRepository = Mockito.mock(AnnotationScoreRepository.class);
        properties = new DiagnoseProperties();
        aggregator = new MetricAggregator(sampleRepository, scoreRepository, properties);
        when(scoreRepository.findBySampleIdInOrderBySampleIdAsc(anyList())).thenReturn(List.of());
    }

    @Test
    void groupsByKbAndExperimentAndComputesRatios() {
        LocalDateTime now = LocalDateTime.of(2026, 11, 24, 12, 0);
        List<RetrievalSampleEntity> rows = new ArrayList<>();
        rows.add(sample(1, "kb-a", "baseline", "baseline", "sig1", 0, 100L, "MISS", null, null, now));
        rows.add(sample(2, "kb-a", "baseline", "baseline", "sig1", 1, 200L, "HIT_L1", null, null, now));
        rows.add(sample(3, "kb-a", "exp1", "variant-A", "sig2", 4, 6_000L, "MISS",
                "USER_FEEDBACK", "HALLUCINATION", now));
        rows.add(sample(4, "kb-b", "baseline", "baseline", "sig1", 3, 300L, "HIT_L2", null, null, now));
        when(sampleRepository.findByCreatedAtGreaterThanEqualOrderBySampleIdAsc(any())).thenReturn(rows);

        List<MetricSnapshot> snapshots = aggregator.aggregate(now.minusMinutes(5), now, null);
        assertEquals(2, snapshots.size());
        MetricSnapshot kbA = snapshots.get(0);
        assertEquals("kb-a", kbA.getKbId());
        assertEquals(3, kbA.getSampleCount());
        GroupMetric overall = kbA.getOverall();
        assertEquals(3, overall.getSampleCount());
        assertEquals((0 + 1 + 4) / 3.0, overall.getAvgHits(), 1e-9);
        assertEquals(2.0 / 3, overall.getLowRecallRatio(), 1e-9);
        assertEquals(1.0 / 3, overall.getEmptyRecallRatio(), 1e-9);
        assertEquals(1.0 / 3, overall.getNegFeedbackRatio(), 1e-9);
        assertEquals(1.0 / 3, overall.getCacheHitRate(), 1e-9);
        assertEquals(2, kbA.getGroups().size());
        assertEquals(2, kbA.getGroups().get(0).getSampleCount());
        assertEquals("exp1", kbA.getGroups().get(1).getExpId());
    }

    @Test
    void computesP95AndTimeoutRatio() {
        LocalDateTime now = LocalDateTime.of(2026, 11, 24, 12, 0);
        List<RetrievalSampleEntity> rows = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            long latency = i * 1_000L;
            rows.add(sample(i, "kb-a", "baseline", "baseline", "sig1", 2, latency, "MISS", null, null, now));
        }
        when(sampleRepository.findByCreatedAtGreaterThanEqualOrderBySampleIdAsc(any())).thenReturn(rows);

        MetricSnapshot snapshot = aggregator.aggregate(now.minusMinutes(5), now, null).get(0);
        assertEquals(19_000L, snapshot.getOverall().getP95LatencyMs());
        assertEquals(0.90, snapshot.getOverall().getTimeoutRatio(), 1e-9);
    }

    @Test
    void averagesUsefulnessFromAnnotationScores() {
        LocalDateTime now = LocalDateTime.of(2026, 11, 24, 12, 0);
        List<RetrievalSampleEntity> rows = List.of(
                sample(1, "kb-a", "baseline", "baseline", "sig1", 3, 100L, "MISS", null, null, now),
                sample(2, "kb-a", "baseline", "baseline", "sig1", 4, 120L, "MISS", null, null, now));
        when(sampleRepository.findByCreatedAtGreaterThanEqualOrderBySampleIdAsc(any())).thenReturn(rows);
        AnnotationScoreEntity s1 = new AnnotationScoreEntity();
        s1.setSampleId(1L);
        s1.setUsefulnessScore(5);
        AnnotationScoreEntity s2 = new AnnotationScoreEntity();
        s2.setSampleId(2L);
        s2.setUsefulnessScore(2);
        when(scoreRepository.findBySampleIdInOrderBySampleIdAsc(anyList())).thenReturn(List.of(s1, s2));

        MetricSnapshot snapshot = aggregator.aggregate(now.minusMinutes(5), now, null).get(0);
        assertEquals(3.5, snapshot.getOverall().getAvgUsefulness(), 1e-9);
    }

    @Test
    void usefulnessIsMinusOneWhenNoScores() {
        LocalDateTime now = LocalDateTime.of(2026, 11, 24, 12, 0);
        when(sampleRepository.findByCreatedAtGreaterThanEqualOrderBySampleIdAsc(any()))
                .thenReturn(List.of(sample(1, "kb-a", "baseline", "baseline", "sig1", 2, 100L,
                        "MISS", null, null, now)));
        MetricSnapshot snapshot = aggregator.aggregate(now.minusMinutes(5), now, null).get(0);
        assertEquals(-1.0, snapshot.getOverall().getAvgUsefulness(), 1e-9);
    }

    @Test
    void filtersByOnlyKbAndSkipsNullKb() {
        LocalDateTime now = LocalDateTime.of(2026, 11, 24, 12, 0);
        List<RetrievalSampleEntity> rows = List.of(
                sample(1, "kb-a", "baseline", "baseline", "sig1", 2, 100L, "MISS", null, null, now),
                sample(2, "kb-b", "baseline", "baseline", "sig1", 2, 100L, "MISS", null, null, now),
                sample(3, null, "baseline", "baseline", "sig1", 2, 100L, "MISS", null, null, now));
        when(sampleRepository.findByCreatedAtGreaterThanEqualOrderBySampleIdAsc(any())).thenReturn(rows);

        List<MetricSnapshot> onlyA = aggregator.aggregate(now.minusMinutes(5), now, "kb-a");
        assertEquals(1, onlyA.size());
        assertEquals("kb-a", onlyA.get(0).getKbId());
        List<MetricSnapshot> all = aggregator.aggregate(now.minusMinutes(5), now, null);
        assertEquals(2, all.size());
    }

    @Test
    void truncatesToMaxSamplesKeepingRecentTail() {
        LocalDateTime now = LocalDateTime.of(2026, 11, 24, 12, 0);
        properties.setMaxSamples(100);
        List<RetrievalSampleEntity> rows = new ArrayList<>();
        for (int i = 1; i <= 150; i++) {
            rows.add(sample(i, "kb-a", "baseline", "baseline", "sig1", 2, 100L, "MISS", null, null, now));
        }
        when(sampleRepository.findByCreatedAtGreaterThanEqualOrderBySampleIdAsc(any())).thenReturn(rows);

        MetricSnapshot snapshot = aggregator.aggregate(now.minusMinutes(5), now, null).get(0);
        assertEquals(100, snapshot.getSampleCount());
        assertEquals(150L, snapshot.getOverall().getTopSampleIds().get(0));
        assertEquals(5, snapshot.getOverall().getTopSampleIds().size());
    }

    @Test
    void groupsWithEnoughFiltersSmallGroups() {
        MetricSnapshot snapshot = new MetricSnapshot();
        GroupMetric small = new GroupMetric();
        small.setSampleCount(2);
        GroupMetric big = new GroupMetric();
        big.setSampleCount(9);
        snapshot.setGroups(List.of(small, big));
        assertNotNull(snapshot.groupsWithEnough(5));
        assertEquals(1, snapshot.groupsWithEnough(5).size());
        assertTrue(snapshot.groupsWithEnough(1).size() == 2);
    }

    @Test
    void skipsSamplesAfterWindowEnd() {
        LocalDateTime now = LocalDateTime.of(2026, 11, 24, 12, 0);
        List<RetrievalSampleEntity> rows = List.of(
                sample(1, "kb-a", "baseline", "baseline", "sig1", 2, 100L, "MISS", null, null, now),
                sample(2, "kb-a", "baseline", "baseline", "sig1", 2, 100L, "MISS", null, null,
                        now.plusMinutes(1)));
        when(sampleRepository.findByCreatedAtGreaterThanEqualOrderBySampleIdAsc(any())).thenReturn(rows);
        MetricSnapshot snapshot = aggregator.aggregate(now.minusMinutes(5), now, null).get(0);
        assertEquals(1, snapshot.getSampleCount());
    }

    private RetrievalSampleEntity sample(Integer id, String kbId, String expId, String version, String sig,
                                        int hits, Long latency, String cache, String source,
                                        String feedback, LocalDateTime at) {
        RetrievalSampleEntity s = new RetrievalSampleEntity();
        s.setSampleId(id == null ? null : id.longValue());
        s.setKbId(kbId);
        s.setExpId(expId);
        s.setVersion(version);
        s.setStrategySig(sig);
        s.setHitCount(hits);
        s.setLatencyMs(latency == null ? null : latency.intValue());
        s.setCacheStatus(cache);
        s.setSource(source);
        s.setFeedbackType(feedback);
        s.setCreatedAt(at);
        s.setQueryText("q" + id);
        s.setTraceId("trace-" + id);
        return s;
    }
}
