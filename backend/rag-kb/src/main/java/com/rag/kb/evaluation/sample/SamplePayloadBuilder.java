package com.rag.kb.evaluation.sample;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.rag.retrieve.HybridChunk;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 样本 JSON 构建器 SamplePayloadBuilder（P23 交付物 2 / 门禁②）
 * ----------------------------------------------------------------------------
 * recallJson：从融合候选的原始分反推两路召回（vectorScore>0 / bm25Score>0），
 *             记录 docId、chunkIndex、原始分，用于离线复算融合过程。
 * fusedJson ：最终 topN（按配置截断），记录 docId / chunkIndex / title / 双路分 /
 *             融合分 / 来源 / 正文（截断 2000 字符），用于人工标注与离线复现。
 *
 * 只做序列化，不做业务判定；异常由调用方兜底（采样失败绝不影响检索）。
 * ============================================================================
 */
public class SamplePayloadBuilder {

    /** 正文截断长度（样本表格是 LONGTEXT，但避免超大正文）。 */
    static final int CONTENT_MAX_CHARS = 2000;

    private final ObjectMapper objectMapper;

    public SamplePayloadBuilder(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
    }

    /** 原始召回片段描述。 */
    public record RecallChunk(long docId, int chunkIndex, double score) {
    }

    /**
     * 构建载荷。
     *
     * @param kbId        空间
     * @param expId       实验
     * @param version     版本
     * @param query       问句
     * @param strategySig 策略签名
     * @param experimentSig 实验签名
     * @param cacheStatus 缓存状态
     * @param traceId     链路 ID
     * @param latencyMs   耗时
     * @param chunks      检索结果
     * @param topN        保存条数
     * @return 载荷
     */
    public RetrievalSamplePayload build(String kbId, String expId, String version, String query,
                                        String strategySig, String experimentSig, String cacheStatus,
                                        String traceId, int latencyMs, List<HybridChunk> chunks, int topN) {
        List<HybridChunk> safe = chunks == null ? List.of() : chunks;
        List<RecallChunk> vector = new ArrayList<>();
        List<RecallChunk> bm25 = new ArrayList<>();
        for (HybridChunk c : safe) {
            if (c.vectorScore() > 0) {
                vector.add(new RecallChunk(c.docId(), c.chunkIndex(), c.vectorScore()));
            }
            if (c.bm25Score() > 0) {
                bm25.add(new RecallChunk(c.docId(), c.chunkIndex(), c.bm25Score()));
            }
        }
        Map<String, Object> recall = new LinkedHashMap<>();
        recall.put("vector", vector);
        recall.put("bm25", bm25);

        List<Map<String, Object>> fused = new ArrayList<>();
        int limit = Math.min(Math.max(1, topN), safe.size());
        for (int i = 0; i < limit; i++) {
            HybridChunk c = safe.get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("docId", c.docId());
            m.put("chunkIndex", c.chunkIndex());
            m.put("title", c.title());
            m.put("vectorScore", c.vectorScore());
            m.put("bm25Score", c.bm25Score());
            m.put("score", c.rrfScore());
            m.put("source", c.source());
            m.put("content", truncate(c.content(), CONTENT_MAX_CHARS));
            fused.add(m);
        }
        return new RetrievalSamplePayload(kbId, expId, version, truncate(query, 1000),
                strategySig, experimentSig, cacheStatus, traceId, Math.max(0, latencyMs),
                safe.size(), toJson(recall), toJson(fused), System.currentTimeMillis());
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return "[]";
        }
    }

    static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
