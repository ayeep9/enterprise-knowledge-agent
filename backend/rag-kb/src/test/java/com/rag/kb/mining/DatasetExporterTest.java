package com.rag.kb.mining;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.kb.entity.RetrievalSampleEntity;
import com.rag.kb.repository.RetrievalSampleRepository;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

/** P29 门禁③：SFT JSONL messages 结构、正负例配对、元信息与 CSV 清单。 */
class DatasetExporterTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private final RetrievalSampleRepository repository = Mockito.mock(RetrievalSampleRepository.class);

    private final DatasetExporter exporter =
            new DatasetExporter(mapper, new MiningProperties(), repository);

    @Test
    void exportsJsonlWithPositiveNegativeAndSignatureMetadata() throws Exception {
        RetrievalSampleEntity sample = sample();
        when(repository.findBySampleIdIn(anyList())).thenReturn(List.of(sample));
        when(repository.saveAll(anyList())).thenReturn(List.of(sample));

        DatasetExporter.ExportResult result = exporter.export("kb-a", List.of(sample), "jsonl");

        assertThat(result.rows()).isEqualTo(1);
        assertThat(result.sha256()).hasSize(64);
        assertThat(result.content().trim().split("\n")).hasSize(1);
        JsonNode line = mapper.readTree(result.content().trim());
        assertThat(line.get("messages")).hasSize(3);
        assertThat(line.get("messages").get(0).get("role").asText()).isEqualTo("system");
        assertThat(line.get("messages").get(1).get("content").asText()).isEqualTo("报销标准？");
        assertThat(line.get("messages").get(2).get("content").asText()).isEqualTo("高分正文");
        JsonNode meta = line.get("metadata");
        assertThat(meta.get("strategySig").asText()).isEqualTo("strategy-1");
        assertThat(meta.get("experimentSig").asText()).isEqualTo("exp-sig");
        assertThat(meta.get("expId").asText()).isEqualTo("e1");
        assertThat(meta.get("version").asText()).isEqualTo("v1");
        assertThat(meta.get("traceId").asText()).isEqualTo("trace-1");
        assertThat(meta.get("positive").get("docId").asInt()).isEqualTo(10);
        assertThat(meta.get("negative").get("docId").asInt()).isEqualTo(11);
        assertThat(sample.getExportBatchId()).isEqualTo(result.batchId());
    }

    @Test
    void exportsCsvManifestWithHeaderAndPairColumns() {
        RetrievalSampleEntity sample = sample();
        when(repository.findBySampleIdIn(anyList())).thenReturn(List.of(sample));
        when(repository.saveAll(anyList())).thenReturn(List.of(sample));

        DatasetExporter.ExportResult result = exporter.export("kb-a", List.of(sample), "csv");

        assertThat(result.format()).isEqualTo("csv");
        assertThat(result.content()).contains("sampleId,query,kbId");
        assertThat(result.content()).contains("positiveDocId,positiveChunkIndex,negativeDocId,negativeChunkIndex");
        assertThat(result.content()).contains("报销标准？");
        assertThat(result.content()).contains("10,0,11,0");
    }

    private RetrievalSampleEntity sample() {
        RetrievalSampleEntity sample = new RetrievalSampleEntity();
        sample.setSampleId(100L);
        sample.setKbId("kb-a");
        sample.setQueryText("报销标准？");
        sample.setExpId("e1");
        sample.setVersion("v1");
        sample.setStrategySig("strategy-1");
        sample.setExperimentSig("exp-sig");
        sample.setTraceId("trace-1");
        sample.setMiningLabel("LOW_SCORE");
        sample.setMiningLevel("MEDIUM");
        sample.setFusedJson("[{\"docId\":11,\"chunkIndex\":0,\"score\":0.2,\"content\":\"低分正文\"},"
                + "{\"docId\":10,\"chunkIndex\":0,\"score\":0.9,\"content\":\"高分正文\"}]");
        sample.setRecallJson("{\"vector\":[],\"bm25\":[]}");
        return sample;
    }
}
