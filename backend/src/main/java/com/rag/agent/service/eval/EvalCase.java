package com.rag.agent.service.eval;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/**
 * ============================================================================
 * 评测用例 EvalCase（P3：demo.json 中每条 case 的结构）
 * ----------------------------------------------------------------------------
 * 字段与 src/main/resources/eval/demo.json 一一对应：
 *
 * @param question      用户问题
 * @param type          用例类型：KB(知识库) / WEATHER / CHITCHAT / OVERSCOPE(越权拦截)
 * @param expectedDocIds 期望命中文档 ID（KB 类必填，评测 recall@k / MRR 的金标准）
 * @param expectedIntent 期望路由意图：RAG / WEATHER / CHITCHAT / HIGH_RISK
 * @param note          备注（演示说明，不参与计算）
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record EvalCase(String question, String type, List<Long> expectedDocIds,
                       String expectedIntent, String note) {
}
