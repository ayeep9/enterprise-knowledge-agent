package com.rag.agent.service.agent;

import com.rag.common.llm.ModelGateway;
import com.rag.common.util.TextSnippet;
import com.rag.common.llm.Usage;
import com.rag.common.obs.TokenUsageRecorder;
import com.rag.rag.retrieve.HybridChunk;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ============================================================================
 * RAG 子代理 RagSubAgent（P3：独立提示词 + 独立消息缓冲，检索上下文隔离）
 * ----------------------------------------------------------------------------
 * 职责：
 *   1. 用 {@link HybridRetriever} 混合检索（向量+BM25+RRF+精排）拿到片段；
 *   2. 用独立 system 提示词让 LLM 基于片段提炼 ≤200 字精简摘要；
 *   3. 只把摘要 + 命中 docId 列表返回 MainAgent（原始片段不外泄，隔离上下文）。
 *
 * 上下文隔离方案（演示）：
 *   子代理自建 messages（system=子代理人设，user=问题+片段），不共享 MainAgent
 *   的会话历史缓冲；MainAgent 只看得到摘要。
 *
 * 演示代码（Demo）：
 *   - 摘要硬截断 200 字；片段正文截断 300 字；
 * 生产推荐写法（Prod）：
 *   - 子代理换交叉编码器（bge-reranker-v2）精排后再摘要；
 *   - 摘要长度按「问答点数量」动态控制而非固定 200 字；
 *   - 零命中时子代理直接输出拒答语并打 ZERO_HIT 坏例（BadCaseService）。
 */
@Slf4j
@Component
public class RagSubAgent {

    /** 摘要最大字符数（契约 P3：≤200 字精简摘要） */
    public static final int SUMMARY_MAX_CHARS = 200;

    /** 单片段正文进入子代理 prompt 的最大字符数 */
    private static final int CHUNK_MAX_CHARS = 300;

    /** 子代理独立 system 提示词（与 MainAgent 人设完全隔离） */
    private static final String SUB_SYSTEM =
            "你是企业知识库 RAG 子代理。你只能依据给定的「检索片段」作答，"
            + "用不超过 200 个汉字提炼与问题直接相关的要点（含文档标题与关键结论）。"
            + "规则：1) 片段为空或与问题无关时，只回复「资料未提及」；"
            + "2) 不得编造片段之外的信息；3) 不要输出客套话与无关解释。";

    /** 混合检索端口（local 进程内 / openfeign 远程 rag-rag，P4-1 切换点） */
    private final RetrievePort retriever;

    /** LLM 网关（子代理独立调用通道） */
    private final ModelGateway gateway;

    /** 工具留痕（检索调用落 tool_records） */
    private final TokenUsageRecorder recorder;

    /**
     * Spring 构造注入。
     *
     * @param retriever 检索端口（P4-1：local HybridRetriever / openfeign rag-rag）
     * @param gateway   LLM 网关
     * @param recorder  工具留痕
     */
    public RagSubAgent(RetrievePort retriever, ModelGateway gateway, TokenUsageRecorder recorder) {
        this.retriever = retriever;
        this.gateway = gateway;
        this.recorder = recorder;
    }

    /**
     * 执行 RAG 子代理链路。
     *
     * @param query         用户问题（原始或改写后）
     * @param visibleDocIds 当前用户可见 doc_id（权限范围快照）
     * @return 子代理结果（摘要 + 命中 docId；检索异常按零命中兜底）
     */
    public SubAgentResult run(String query, Set<Long> visibleDocIds) {
        long start = System.currentTimeMillis();

        // 1) 混合检索（异常降级为零命中，不抛出打断主链路）
        List<HybridChunk> chunks;
        try {
            chunks = retriever.retrieve(query, visibleDocIds);
        } catch (Exception e) {
            log.warn("[RagSubAgent] 检索异常按零命中兜底: {}", e.getMessage());
            recorder.record(null, null, "knowledge_retrieval",
                    Map.of("query", query), "检索异常: " + e.getMessage(),
                    System.currentTimeMillis() - start);
            return new SubAgentResult("RAG", "资料未提及", List.of(), Usage.EMPTY, true);
        }

        // 2) 保序去重提取命中 docId（评测 recall@k 数据源）
        List<Long> hitDocIds = new ArrayList<>();
        for (HybridChunk c : chunks) {
            if (!hitDocIds.contains(c.docId())) {
                hitDocIds.add(c.docId());
            }
        }

        // 2.1) 零命中短路（演示语义）：直接返回固定拒答语，不再调用 LLM，
        //      避免模型对着空上下文"脑补"出内容（幻觉根因）；
        //      与 BadCaseService.ZERO_HIT 规则语义一致（MainAgent 侧登记坏例）。
        if (chunks.isEmpty()) {
            String refusal = "资料未提及：已授权知识库中未检索到相关内容。";
            recorder.record(null, null, "knowledge_retrieval",
                    Map.of("query", query, "hits", 0),
                    "零命中短路拒答", System.currentTimeMillis() - start);
            log.info("[RagSubAgent] query={} 零命中短路拒答", query);
            return new SubAgentResult("RAG", refusal, List.of(), Usage.EMPTY, true);
        }

        // 3) 子代理独立消息缓冲：system 人设 + user(问题+片段)
        String context = buildContext(chunks, query);
        List<ModelGateway.ChatMessage> msgs = List.of(
                new ModelGateway.ChatMessage("system", SUB_SYSTEM),
                new ModelGateway.ChatMessage("user",
                        "问题：" + query + "\n\n检索片段：\n" + context));

        // 4) LLM 摘要（失败兜底拒答）
        String summary;
        Usage usage = Usage.EMPTY;
        try {
            ModelGateway.ChatResult r = gateway.chat(msgs);
            summary = (r.answer() == null ? "" : r.answer().trim());
            usage = r.usage();
        } catch (Exception e) {
            log.warn("[RagSubAgent] LLM 摘要失败按拒答兜底: {}", e.getMessage());
            summary = "资料未提及";
        }
        summary = truncateSummary(summary);

        recorder.record(null, null, "knowledge_retrieval",
                Map.of("query", query, "hits", chunks.size()),
                "命中" + chunks.size() + "片, docIds=" + hitDocIds,
                System.currentTimeMillis() - start);
        log.info("[RagSubAgent] query={} 命中{}片 docIds={}, 摘要={}",
                query, chunks.size(), hitDocIds, summary.length());
        return new SubAgentResult("RAG", summary, List.copyOf(hitDocIds), usage, chunks.isEmpty());
    }

    /**
     * 把片段拼为子代理 prompt 文本（含 docId/标题）。
     * <p>P8：长片段按 query 关键词开窗（{@link TextSnippet}），避免只取前缀而丢失
     * 片段中部证据（如「第三章 请假流程」），导致召回命中却摘要为「资料未提及」。</p>
     *
     * @param chunks 精排后片段
     * @param query  用户问题
     * @return 拼接文本
     */
    private String buildContext(List<HybridChunk> chunks, String query) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < chunks.size(); i++) {
            HybridChunk c = chunks.get(i);
            String body = TextSnippet.window(c.content() == null ? "" : c.content(), query, CHUNK_MAX_CHARS);
            sb.append("[").append(i + 1).append("] docId=").append(c.docId())
                    .append(" 《").append(c.title() == null ? "" : c.title()).append("》: ")
                    .append(body).append('\n');
        }
        return sb.toString();
    }

    /**
     * 摘要截断（≤200 字；空摘要兜底为拒答语，单测覆盖）。
     *
     * @param raw 模型原始摘要
     * @return 截断后的摘要
     */
    public static String truncateSummary(String raw) {
        if (raw == null || raw.isBlank()) {
            return "资料未提及";
        }
        String s = raw.trim();
        return s.length() <= SUMMARY_MAX_CHARS ? s : s.substring(0, SUMMARY_MAX_CHARS);
    }
}