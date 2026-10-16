package com.rag.agent.service.llm;

/**
 * ============================================================================
 * LLM token 用量记录 Usage（契约 §6：tokens:{prompt,completion,total}）
 * ----------------------------------------------------------------------------
 * @param promptTokens     提示词 token 数
 * @param completionTokens 生成 token 数
 * @param totalTokens      合计
 */
public record Usage(int promptTokens, int completionTokens, int totalTokens) {

    /** 空用量（LLM 未返回 usage 时的占位） */
    public static final Usage EMPTY = new Usage(0, 0, 0);

    /**
     * 从 OpenAI 兼容 usage 节点构建。
     *
     * @param prompt     prompt_tokens
     * @param completion completion_tokens
     * @param total      total_tokens
     * @return Usage 实例
     */
    public static Usage of(int prompt, int completion, int total) {
        return new Usage(prompt, completion, total);
    }
}
