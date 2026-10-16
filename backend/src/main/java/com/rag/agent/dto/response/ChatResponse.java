package com.rag.agent.dto.response;

import com.rag.agent.service.llm.Usage;
import lombok.Data;

import java.util.List;

/**
 * 问答响应 DTO（契约 §6：POST /api/chat）。
 * { reply, traceId, latencyMs, tokens:{prompt,completion,total}, agentSteps:[...], sessionId }
 */
@Data
public class ChatResponse {

    /** 最终答案 */
    private String reply;

    /** 全链路 traceId */
    private String traceId;

    /** 耗时（毫秒） */
    private long latencyMs;

    /** token 用量 */
    private Tokens tokens;

    /** Agent 步骤（P1 简化：仅一条 ANSWER 步骤） */
    private List<AgentStep> agentSteps;

    /** 会话 ID */
    private Long sessionId;

    /**
     * token 用量嵌套结构。
     *
     * @param prompt     prompt_tokens
     * @param completion completion_tokens
     * @param total      total_tokens
     */
    public record Tokens(int prompt, int completion, int total) {
        /**
         * 从 Usage 转换。
         *
         * @param u Usage
         * @return Tokens
         */
        public static Tokens from(Usage u) {
            return new Tokens(u.promptTokens(), u.completionTokens(), u.totalTokens());
        }
    }

    /**
     * Agent 步骤条目（契约 §6 SSE step 事件结构的响应镜像）。
     *
     * @param type   步骤类型（P1 仅 ANSWER）
     * @param detail 详情
     */
    public record AgentStep(String type, Object detail) {
    }
}
