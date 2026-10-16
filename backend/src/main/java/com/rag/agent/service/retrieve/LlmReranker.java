package com.rag.agent.service.retrieve;

import com.rag.agent.service.llm.ModelGateway;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * ============================================================================
 * LLM 打分重排器（可选实现，默认关闭）
 * ----------------------------------------------------------------------------
 * 用法：配置 rag.retrieval.reranker=llm 启用。
 * 对每个候选片段让 LLM 打 0~10 相关性分，按分重排。
 *
 * 演示代码（Demo）：逐片段串行调用 LLM，8 个候选就是 8 次调用，延迟不可接受；
 * 生产推荐写法（Prod）：
 *   - 不要用生成式 LLM 做精排！应使用交叉编码器（cross-encoder）：
 *     bge-reranker-v2-m3 本地 GPU 推理，或 Cohere Rerank API 批量打分；
 *   - 本类仅作「存在 llm 实现可切换」的占位演示，线上禁止开启。
 */
@Slf4j
@Component
public class LlmReranker implements Reranker {

    /** LLM 网关 */
    private final ModelGateway gateway;

    /**
     * Spring 构造注入。
     *
     * @param gateway LLM 网关
     */
    public LlmReranker(ModelGateway gateway) {
        this.gateway = gateway;
    }

    /**
     * 实现名（与 rag.retrieval.reranker=llm 对应）。
     *
     * @return "llm"
     */
    @Override
    public String name() {
        return "llm";
    }

    /**
     * LLM 逐候选打分重排。
     *
     * @param query     用户问题
     * @param candidates RRF 融合后候选
     * @return 重排后的列表；任一片段打分异常则保留原相对顺序
     */
    @Override
    public List<HybridChunk> rerank(String query, List<HybridChunk> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        List<Scored> out = new ArrayList<>();
        for (HybridChunk c : candidates) {
            double score = scoreOne(query, c.content());
            out.add(new Scored(c, score));
        }
        out.sort(Comparator.comparingDouble(Scored::score).reversed());
        List<HybridChunk> result = new ArrayList<>(out.size());
        for (Scored s : out) {
            result.add(s.chunk);
        }
        return result;
    }

    /**
     * 单片段相关性打分（0~10）。
     *
     * @param query   用户问题
     * @param content 片段正文
     * @return 分数（异常时回退为该片段 rrfScore 对应的保守分 0）
     */
    private double scoreOne(String query, String content) {
        try {
            String prompt = "问题：" + query + "\n片段：" + content
                    + "\n请只输出一个 0 到 10 的数字，表示片段对问题的相关性：";
            String ans = gateway.chat(List.of(new ModelGateway.ChatMessage("user", prompt))).answer();
            return Double.parseDouble(ans.trim().replaceAll("[^0-9.]", ""));
        } catch (Exception e) {
            log.warn("[LlmReranker] 打分失败，回退 0 分: {}", e.getMessage());
            return 0;
        }
    }

    /** 打分临时条目。 */
    private record Scored(HybridChunk chunk, double score) {
    }
}
