package com.rag.agent.service.agent;

import com.rag.agent.feign.RagRetrieveFeignClient;
import com.rag.rag.retrieve.HybridChunk;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * openfeign 模式：经 Nacos 发现 rag-rag，调 POST /internal/retrieve 远程混合检索。
 * 把远程 JSON 片段还原为 HybridChunk（远程不回传原始分，向量/BM25/RRF 分置 0，仅用于日志溯源）。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "rag.call-mode", havingValue = "openfeign")
public class RemoteRetrievePort implements RetrievePort {

    private final RagRetrieveFeignClient feign;

    public RemoteRetrievePort(RagRetrieveFeignClient feign) {
        this.feign = feign;
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<HybridChunk> retrieve(String query, Set<Long> visibleDocIds) {
        Map<String, Object> body = Map.of(
                "query", query,
                "visibleDocIds", new ArrayList<>(visibleDocIds));
        Map<String, Object> resp = feign.retrieve(body);
        List<Map<String, Object>> raw = (List<Map<String, Object>>)
                resp.getOrDefault("chunks", List.of());
        List<HybridChunk> out = new ArrayList<>();
        for (Map<String, Object> c : raw) {
            long docId = ((Number) c.getOrDefault("docId", 0L)).longValue();
            int chunkIndex = ((Number) c.getOrDefault("chunkIndex", 0)).intValue();
            String title = String.valueOf(c.getOrDefault("title", ""));
            String content = String.valueOf(c.getOrDefault("content", ""));
            out.add(new HybridChunk(docId, chunkIndex, title, content, 0d, 0d, 0d, "remote"));
        }
        log.info("[RemoteRetrievePort] rag-rag /internal/retrieve query={} 命中{}片(远程)", query, out.size());
        return out;
    }
}
