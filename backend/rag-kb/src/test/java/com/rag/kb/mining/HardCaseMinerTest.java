package com.rag.kb.mining;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.kb.entity.AnnotationScoreEntity;
import com.rag.kb.entity.RetrievalSampleEntity;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** P29 门禁②：四类难例标签与等级/规则可追溯。 */
class HardCaseMinerTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private final MiningProperties properties = new MiningProperties();

    private final RetrievalSampleCleaner cleaner = new RetrievalSampleCleaner(mapper, properties);

    private final HardCaseMiner miner = new HardCaseMiner(mapper, properties);

    @Test
    void detectsZeroRecallLowScoreHallucinationAndAbDivergence() {
        List<RetrievalSampleEntity> samples = new ArrayList<>();
        samples.add(zeroRecall(1L));
        samples.add(scored(2L, "低分问句", 2, 2, 2));
        RetrievalSampleEntity hallucination = scored(3L, "幻觉问句", 5, 5, 5);
        hallucination.setFeedbackType("HALLUCINATION");
        samples.add(hallucination);
        // A/B 两组：exp-a 高分 5，exp-b 低分 2，各 5 条
        for (int i = 0; i < 5; i++) {
            samples.add(grouped(10L + i, "exp-a", "v1", 5.0));
            samples.add(grouped(20L + i, "exp-b", "v1", 2.0));
        }

        Map<Long, List<AnnotationScoreEntity>> scores = new HashMap<>();
        scores.put(2L, List.of(score(2L, 2, 2, 2, false, null)));
        scores.put(3L, List.of(score(3L, 5, 5, 5, false, null)));
        for (int i = 0; i < 5; i++) {
            scores.put(10L + i, List.of(score(10L + i, 5, 5, 5, false, null)));
            scores.put(20L + i, List.of(score(20L + i, 2, 2, 2, false, null)));
        }

        HardCaseMiner.MiningResult result = miner.mine("kb-a", cleaner.clean(samples).samples(), scores);

        assertThat(result.byType().get(HardCaseMiner.ZERO_RECALL)).isGreaterThanOrEqualTo(1);
        assertThat(result.byType().get(HardCaseMiner.LOW_SCORE)).isGreaterThanOrEqualTo(1);
        assertThat(result.byType().get(HardCaseMiner.HALLUCINATION)).isEqualTo(1);
        assertThat(result.byType().get(HardCaseMiner.AB_DIVERGENCE)).isGreaterThanOrEqualTo(5);
        assertThat(result.cases()).anyMatch(c -> c.labels().contains(HardCaseMiner.HALLUCINATION)
                && HardCaseMiner.LEVEL_CRITICAL.equals(c.level())
                && !c.rules().isEmpty());
        assertThat(result.cases()).anyMatch(c -> c.labels().contains(HardCaseMiner.ZERO_RECALL)
                && HardCaseMiner.LEVEL_HIGH.equals(c.level()));
        assertThat(result.cases().stream()
                .filter(c -> c.labels().contains(HardCaseMiner.AB_DIVERGENCE))
                .allMatch(c -> c.labels().contains(HardCaseMiner.LOW_SCORE)));
    }

    private RetrievalSampleEntity zeroRecall(Long id) {
        RetrievalSampleEntity sample = base(id, "零召回问句", 3, null);
        sample.setHitCount(0);
        return sample;
    }

    private RetrievalSampleEntity scored(Long id, String query, int r, int p, int u) {
        RetrievalSampleEntity sample = base(id, query, 3, null);
        sample.setRecallJson(threeChunks());
        return sample;
    }

    private RetrievalSampleEntity grouped(Long id, String expId, String version, double score) {
        RetrievalSampleEntity sample = base(id, "分组问句" + id, 3, null);
        sample.setExpId(expId);
        sample.setVersion(version);
        sample.setRecallJson(threeChunks());
        return sample;
    }

    private RetrievalSampleEntity base(Long id, String query, int hit, String recallJson) {
        RetrievalSampleEntity sample = new RetrievalSampleEntity();
        sample.setSampleId(id);
        sample.setKbId("kb-a");
        sample.setQueryText(query);
        sample.setHitCount(hit);
        sample.setFusedJson("[{\"docId\":1,\"chunkIndex\":0,\"score\":0.8,\"content\":\"正文\"}]");
        sample.setRecallJson(recallJson == null ? "{\"vector\":[],\"bm25\":[]}" : recallJson);
        return sample;
    }

    private String threeChunks() {
        return "{\"vector\":[{\"docId\":1,\"chunkIndex\":0},{\"docId\":2,\"chunkIndex\":0},"
                + "{\"docId\":3,\"chunkIndex\":0}],\"bm25\":[]}";
    }

    private AnnotationScoreEntity score(Long sampleId, int r, int p, int u, boolean bad, String badType) {
        AnnotationScoreEntity score = new AnnotationScoreEntity();
        score.setSampleId(sampleId);
        score.setAnnotator("alice");
        score.setRecallScore(r);
        score.setPrecisionScore(p);
        score.setUsefulnessScore(u);
        score.setBadSample(bad);
        score.setBadType(badType);
        return score;
    }
}
