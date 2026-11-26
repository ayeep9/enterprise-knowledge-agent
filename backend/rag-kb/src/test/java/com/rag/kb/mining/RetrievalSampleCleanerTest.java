package com.rag.kb.mining;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.kb.entity.RetrievalSampleEntity;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** P29 门禁②：清洗去重/长度过滤/重复分片剔除。 */
class RetrievalSampleCleanerTest {

    private final RetrievalSampleCleaner cleaner =
            new RetrievalSampleCleaner(new ObjectMapper(), new MiningProperties());

    @Test
    void cleansDuplicatesShortEmptyAndDuplicateChunks() {
        RetrievalSampleEntity first = sample(1L, "如何报销?", "[]");
        RetrievalSampleEntity dup = sample(2L, "如何报销", "[]");
        RetrievalSampleEntity tooShort = sample(3L, "a", "[]");
        RetrievalSampleEntity empty = sample(4L, "  ", "[]");
        RetrievalSampleEntity chunks = sample(5L, "差旅标准是多少", "[\n"
                + "{\"docId\":1,\"chunkIndex\":0,\"score\":0.9,\"content\":\"A\"},\n"
                + "{\"docId\":1,\"chunkIndex\":0,\"score\":0.5,\"content\":\"A-old\"},\n"
                + "{\"docId\":2,\"chunkIndex\":1,\"score\":0.7,\"content\":\"B\"}]");

        RetrievalSampleCleaner.CleanResult result =
                cleaner.clean(List.of(first, dup, tooShort, empty, chunks));

        assertThat(result.total()).isEqualTo(5);
        assertThat(result.kept()).isEqualTo(2);
        assertThat(result.duplicate()).isEqualTo(1);
        assertThat(result.tooShort()).isEqualTo(1);
        assertThat(result.emptyQuery()).isEqualTo(1);
        assertThat(result.lowQuality()).isEqualTo(1);
        assertThat(result.duplicateChunks()).isEqualTo(1);
        assertThat(result.samples()).hasSize(2);
        assertThat(result.samples().get(1).notes()).anyMatch(n -> n.startsWith("DUPLICATE_CHUNK_REMOVED"));
    }

    private RetrievalSampleEntity sample(Long id, String query, String fusedJson) {
        RetrievalSampleEntity sample = new RetrievalSampleEntity();
        sample.setSampleId(id);
        sample.setKbId("kb-a");
        sample.setQueryText(query);
        sample.setFusedJson(fusedJson);
        sample.setRecallJson("{\"vector\":[],\"bm25\":[]}");
        sample.setHitCount(0);
        return sample;
    }
}
