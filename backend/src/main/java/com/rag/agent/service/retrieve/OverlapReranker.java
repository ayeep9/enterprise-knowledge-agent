package com.rag.agent.service.retrieve;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * ============================================================================
 * 演示版 Reranker：分词重叠 + 位置打分
 * ----------------------------------------------------------------------------
 * 打分逻辑（演示公式，非学术实现）：
 *   score = 命中查询词个数 × 1.0 + 5.0 / (首个命中词位置 + 1)
 * 即：命中词越多越好；命中词出现在片段越靠前（越可能是主题句）越好。
 *
 * 分词器（P3 项8 起）：由 {@link Tokenizer} 抽象注入（默认 jieba，可切 hanlp），
 *   与 BM25 索引使用同一分词器，保证「查询词」与「文档词」口径一致。
 *
 * 演示代码（Demo）：零模型成本、毫秒级；仅用于展示「精排」环节存在；
 * 生产推荐写法（Prod）：替换为交叉编码器（cross-encoder）API，
 *   如 bge-reranker-v2-m3（本地推理）或 Cohere Rerank，语义相关性判断远强于词面重叠。
 */
@Component
public class OverlapReranker implements Reranker {

    /** 分词器（P3 项8：与 Bm25Index 同源注入，保证词口径一致） */
    private final Tokenizer tokenizer;

    /**
     * Spring 构造注入。
     *
     * @param tokenizer 生效分词器（@Primary）
     */
    public OverlapReranker(Tokenizer tokenizer) {
        this.tokenizer = tokenizer;
    }

    /**
     * 实现名（与 rag.retrieval.reranker=demo 对应）。
     *
     * @return "demo"
     */
    @Override
    public String name() {
        return "demo";
    }

    /**
     * 按词重叠度重排（不截断，返回全量重排结果；截取由 HybridRetriever 控制）。
     *
     * @param query     用户问题
     * @param candidates RRF 融合后候选
     * @return 重排后的列表
     */
    @Override
    public List<HybridChunk> rerank(String query, List<HybridChunk> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        Set<String> qTokens = new HashSet<>(tokenizer.segment(query == null ? "" : query));
        List<Scored> out = new ArrayList<>();
        for (HybridChunk c : candidates) {
            List<String> docTokens = tokenizer.segment(c.content());
            double score = 0;
            int firstPos = Integer.MAX_VALUE;
            for (String qt : qTokens) {
                int idx = docTokens.indexOf(qt);
                if (idx >= 0) {
                    score += 1.0;
                    if (idx < firstPos) {
                        firstPos = idx;
                    }
                }
            }
            if (firstPos != Integer.MAX_VALUE) {
                // 位置奖励：首个命中词越靠前分越高
                score += 5.0 / (firstPos + 1);
            }
            out.add(new Scored(c, score));
        }
        out.sort(Comparator.comparingDouble(Scored::score).reversed());
        List<HybridChunk> result = new ArrayList<>(out.size());
        for (Scored s : out) {
            result.add(s.chunk);
        }
        return result;
    }

    /** 重排临时打分条目。 */
    private record Scored(HybridChunk chunk, double score) {
    }
}
