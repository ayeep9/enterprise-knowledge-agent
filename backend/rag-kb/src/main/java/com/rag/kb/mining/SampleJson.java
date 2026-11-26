package com.rag.kb.mining;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 样本 JSON 解析工具（P29，离线挖掘/导出共用）。
 * <p>样本载荷格式见 P23 {@code SamplePayloadBuilder}：
 * fusedJson=[{docId,chunkIndex,title,score,content,...}]，recallJson={vector:[...],bm25:[...]}。</p>
 */
@Slf4j
final class SampleJson {

    private SampleJson() {
    }

    /** 融合片段。 */
    record Chunk(Long docId, Integer chunkIndex, String title, double score, String content, String source) {
    }

    /** 解析 fusedJson（非法 JSON 返回空列表，不抛异常）。 */
    static List<Chunk> parseFused(ObjectMapper mapper, String json) {
        List<Chunk> list = new ArrayList<>();
        if (mapper == null || json == null || json.isBlank()) {
            return list;
        }
        try {
            JsonNode root = mapper.readTree(json);
            if (!root.isArray()) {
                return list;
            }
            for (JsonNode n : root) {
                list.add(new Chunk(
                        n.hasNonNull("docId") ? n.get("docId").asLong() : null,
                        n.hasNonNull("chunkIndex") ? n.get("chunkIndex").asInt() : null,
                        n.hasNonNull("title") ? n.get("title").asText() : null,
                        n.hasNonNull("score") ? n.get("score").asDouble() : 0.0,
                        n.hasNonNull("content") ? n.get("content").asText() : null,
                        n.hasNonNull("source") ? n.get("source").asText() : null));
            }
        } catch (Exception e) {
            log.debug("[Mining] fusedJson 解析失败（按空处理） err={}", e.getMessage());
        }
        return list;
    }

    /** 原始召回去重片数（vector+bm25 的 docId:chunkIndex 并集）。 */
    static int recallChunkCount(ObjectMapper mapper, String recallJson) {
        if (mapper == null || recallJson == null || recallJson.isBlank()) {
            return 0;
        }
        Set<String> keys = new LinkedHashSet<>();
        try {
            JsonNode root = mapper.readTree(recallJson);
            for (String path : List.of("vector", "bm25")) {
                JsonNode arr = root.get(path);
                if (arr == null || !arr.isArray()) {
                    continue;
                }
                for (JsonNode n : arr) {
                    String docId = n.hasNonNull("docId") ? n.get("docId").asText() : "?";
                    String idx = n.hasNonNull("chunkIndex") ? n.get("chunkIndex").asText() : "?";
                    keys.add(docId + ":" + idx);
                }
            }
        } catch (Exception e) {
            log.debug("[Mining] recallJson 解析失败（按 0 处理） err={}", e.getMessage());
        }
        return keys.size();
    }
}
