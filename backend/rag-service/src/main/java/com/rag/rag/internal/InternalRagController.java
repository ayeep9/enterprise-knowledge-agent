package com.rag.rag.internal;

import com.rag.rag.retrieve.HybridChunk;
import com.rag.rag.retrieve.HybridRetriever;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * ============================================================================
 * P4-1 rag-service 内部 REST 契约（/internal 前缀，服务间调用，不对公网暴露）
 * ----------------------------------------------------------------------------
 * 职责：把 HybridRetriever 混合检索远程化，供 gateway 经 OpenFeign 调用。
 * 演示（Demo）：鉴权简化——内网调用不校验 X-Auth-Token（生产推荐：内部 token/mTLS）。
 */
@Slf4j
@RestController
@RequestMapping("/internal")
public class InternalRagController {

    private final HybridRetriever retriever;

    public InternalRagController(HybridRetriever retriever) {
        this.retriever = retriever;
    }

    /**
     * 远程检索：query + 可见 docIds → 命中片段列表。
     */
    @PostMapping("/retrieve")
    public Map<String, Object> retrieve(@RequestBody Map<String, Object> body) {
        String query = String.valueOf(body.getOrDefault("query", ""));
        @SuppressWarnings("unchecked")
        Set<Long> visible = ((List<Number>) body.getOrDefault("visibleDocIds", List.of()))
                .stream().map(Number::longValue).collect(Collectors.toSet());
        List<HybridChunk> hits = retriever.retrieve(query, visible);
        List<Map<String, Object>> chunks = new ArrayList<>();
        for (HybridChunk h : hits) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("docId", h.docId());
            m.put("title", h.title());
            String c = h.content();
            m.put("snippet", c.length() > 120 ? c.substring(0, 120) + "…" : c);
            chunks.add(m);
        }
        log.info("[InternalRag] /internal/retrieve query={} 命中{}片", query, hits.size());
        return Map.of("hitCount", hits.size(), "chunks", chunks);
    }
}
