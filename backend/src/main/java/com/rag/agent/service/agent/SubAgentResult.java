package com.rag.agent.service.agent;

import com.rag.agent.service.llm.Usage;

import java.util.List;

/**
 * ============================================================================
 * 子代理执行结果 SubAgentResult（P3：MainAgent ↔ 子代理之间的隔离返回载体）
 * ----------------------------------------------------------------------------
 * 设计要点（上下文隔离）：
 *   子代理只把「≤200 字精简摘要 + 命中 docId 列表」返回给 MainAgent，
 *   检索到的原始片段、天气 API 原始 JSON 等中间材料绝不进入 MainAgent 上下文，
 *   从而控制主代理上下文规模并隔离子代理的幻觉污染。
 *
 * @param subAgent  子代理名（RAG / WEATHER）
 * @param summary   精简摘要（≤200 字；无资料时为「资料未提及」）
 * @param hitDocIds 命中文档 ID 列表（天气子代理为空列表）
 * @param usage     子代理内部 LLM token 用量
 * @param zeroHit   是否零命中（检索类子代理专用，触发 badcase 规则）
 */
public record SubAgentResult(String subAgent, String summary, List<Long> hitDocIds,
                             Usage usage, boolean zeroHit) {
}
