package com.rag.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * 评测参数 EvalProperties（rag.eval.*，P3）
 * ----------------------------------------------------------------------------
 * testSet：评测集 classpath 路径（默认 eval/demo.json）；
 * topK：recall@k / precision@k 的 k 值（与检索 rerankTopN 对齐，默认 5）。
 */
@Data
@ConfigurationProperties(prefix = "rag.eval")
public class EvalProperties {

    /** 评测集 classpath 路径 */
    private String testSet = "eval/demo.json";

    /** recall@k / precision@k 的 k */
    private int topK = 5;
}
