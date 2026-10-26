package com.rag.rag.retrieve;

import com.rag.rag.config.RetrievalProperties;
import com.rag.rag.embedding.EmbeddingClient;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * ============================================================================
 * BGE-M3 重排器 BgeM3RerankProcessor（P8 新增）
 * ----------------------------------------------------------------------------
 * 实现方式（复用现有 Ollama BGE-M3 接口，不新增外部服务）：
 *   1. 批量 embed：texts = [query] + 候选片段（截断 400 字，控制 token 与延迟）；
 *   2. 逐候选计算 cos(queryVec, chunkVec)；
 *   3. 按余弦相似度降序重排，返回全量（topN 截断由编排器统一做）。
 *
 * 与「交叉编码器」的区别（必须说明，避免误导）：
 *   - Ollama 的 bge-m3 暴露的是 **embedding** 接口，本实现属于「双塔向量相似度重排」，
 *     比 jieba 词重叠强（有语义），但弱于 bge-reranker-v2-m3 这类 cross-encoder
 *     （query 与 chunk 拼接过编码器，逐对交互）。生产建议换 cross-encoder 或 Cohere Rerank。
 *   - 因此本类定位：零新增依赖、可开关、可熔断的「语义重排」；融合排序始终是兜底。
 *
 * 性能：一次批量 embedding 调用（默认最多 20 条候选），毫秒~百毫秒级；
 *   候选上限 rag.retrieval.rerank.max-candidates 可下调以控延迟。
 * ============================================================================
 */
@Slf4j
@Component
public class BgeM3RerankProcessor implements RerankProcessor {

    /** 单片段送入 embedding 的最大字符数（超长片段对重排判别力贡献低，且拖慢批量请求） */
    private static final int MAX_CONTENT_CHARS = 400;

    /** Embedding 客户端（bge-m3，1024 维） */
    private final EmbeddingClient embeddingClient;

    /** 检索配置（读取 rerank.max-candidates） */
    private final RetrievalProperties props;

    /**
     * Spring 构造注入。
     *
     * @param embeddingClient Embedding 客户端
     * @param props           检索配置
     */
    public BgeM3RerankProcessor(EmbeddingClient embeddingClient, RetrievalProperties props) {
        this.embeddingClient = embeddingClient;
        this.props = props;
    }

    /** {@inheritDoc} */
    @Override
    public String name() {
        return "bge-m3";
    }

    /** {@inheritDoc} */
    @Override
    public List<HybridChunk> rerank(String query, List<HybridChunk> candidates) throws Exception {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        int maxCand = Math.max(1, props.getRerank().getMaxCandidates());
        int head = Math.min(maxCand, candidates.size());
        List<HybridChunk> top = new ArrayList<>(candidates.subList(0, head));

        List<String> texts = new ArrayList<>(head + 1);
        texts.add(query == null ? "" : query);
        for (HybridChunk c : top) {
            texts.add(truncate(c.content()));
        }
        List<List<Float>> vecs = embeddingClient.embed(texts);
        if (vecs == null || vecs.size() != texts.size()) {
            throw new IllegalStateException("embedding 返回条数与入参不一致: " + (vecs == null ? 0 : vecs.size()) + "/" + texts.size());
        }
        List<Float> q = vecs.get(0);

        List<Scored> scored = new ArrayList<>(head);
        for (int i = 0; i < head; i++) {
            scored.add(new Scored(top.get(i), cosine(q, vecs.get(i + 1))));
        }
        scored.sort(Comparator.comparingDouble(Scored::score).reversed());

        List<HybridChunk> out = new ArrayList<>(candidates.size());
        for (Scored s : scored) {
            out.add(s.chunk());
        }
        // 超出候选上限的尾部保持融合相对顺序（不做精排，避免无限 embedding 调用）
        if (candidates.size() > head) {
            out.addAll(candidates.subList(head, candidates.size()));
        }

        log.debug("[BgeM3Rerank] query={} 候选{} 送入重排{} 前3={}", query, candidates.size(), head,
                scored.stream().limit(3)
                        .map(s -> s.chunk().id() + "=" + String.format("%.4f", s.score()))
                        .toList());
        return out;
    }

    /**
     * 余弦相似度（维度不一致时由调用方保证；此处取较短长度并告警一次）。
     *
     * @param a 向量 A
     * @param b 向量 B
     * @return 余弦相似度（-1~1；任一零向量返回 0）
     */
    static double cosine(List<Float> a, List<Float> b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty() || a.size() != b.size()) {
            return 0.0;
        }
        double dot = 0;
        double na = 0;
        double nb = 0;
        for (int i = 0; i < a.size(); i++) {
            double x = a.get(i);
            double y = b.get(i);
            dot += x * y;
            na += x * x;
            nb += y * y;
        }
        if (na <= 0 || nb <= 0) {
            return 0.0;
        }
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
    }

    /**
     * 截断片段正文。
     *
     * @param content 原文
     * @return 前 400 字（null 安全）
     */
    private String truncate(String content) {
        if (content == null) {
            return "";
        }
        return content.length() > MAX_CONTENT_CHARS ? content.substring(0, MAX_CONTENT_CHARS) : content;
    }

    /**
     * 打分临时条目。
     *
     * @param chunk 片段
     * @param score 余弦分
     */
    private record Scored(HybridChunk chunk, double score) {
    }
}
