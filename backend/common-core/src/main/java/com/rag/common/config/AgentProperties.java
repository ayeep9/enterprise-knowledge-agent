package com.rag.common.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * Agent / 分片 / 检索 综合参数（rag.agent.*）
 * ----------------------------------------------------------------------------
 * P1 用到：分片大小与重叠（契约 §4：500 字 / 50 重叠）、检索 topK、会话窗口；
 * P2/P3 的 Agent 状态机参数后续继续挂在此前缀下扩展。
 */
@Data
@ConfigurationProperties(prefix = "rag.agent")
public class AgentProperties {

    /** 分片目标字符数（契约：500） */
    private int chunkSize = 500;

    /** 分片重叠字符数（契约：50） */
    private int chunkOverlap = 50;

    /** 向量召回 topK（契约 §6：5） */
    private int retrievalTopK = 5;

    /** Redis 会话近期消息窗口长度（演示：10 条） */
    private int sessionRecentWindow = 10;

    /** ===== P2 Agent 状态机参数（rag.agent.*） ===== */

    /** ReAct 最大循环步数（防死循环，契约默认 8） */
    private int maxSteps = 8;

    /** 上下文 token 预算（MessageTruncator，契约默认 6000） */
    private int maxContextTokens = 6000;

    /** 工具调用策略：tools_first=原生 tools 参数；prompt_json=Prompt-JSON 兜底 */
    private String toolStrategy = "tools_first";

    /** 单条工具输出最大字符数（超出截断，防打爆上下文） */
    private int toolOutputMaxChars = 1500;
}
