package com.rag.rag.tool;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.common.util.TextSnippet;
import com.rag.rag.retrieve.HybridRetriever;
import com.rag.rag.retrieve.ScoredChunk;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ============================================================================
 * 知识库检索工具 KnowledgeBaseTool（契约 §4：tool 包）
 * ----------------------------------------------------------------------------
 * 职责：
 *   被 ReAct 循环调用，走 {@link HybridRetriever} 混合检索，
 *   返回精简 JSON（片段数 + 每片段 docId/标题/摘要），不返回全文（控制 token）。
 *
 * 权限说明：
 *   可见文档集合由 ReActLoop 从会话用户解析后，以隐藏参数 __visibleDocIds
 *   注入（演示设计）；生产推荐写法：从 SecurityContext/ThreadLocal 取当前用户，
 *   不信任模型产出的任何身份参数。
 */
@Slf4j
@Component
public class KnowledgeBaseTool implements Tool {

    /** 混合检索编排器 */
    private final HybridRetriever retriever;

    /** JSON 序列化 */
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Spring 构造注入。
     *
     * @param retriever 混合检索器
     */
    public KnowledgeBaseTool(HybridRetriever retriever) {
        this.retriever = retriever;
    }

    /** 工具名（与 SSE 契约示例 TOOL_CALL.tool 对齐） */
    @Override
    public String name() {
        return "knowledge_retrieval";
    }

    /** 工具描述（决定模型何时选用） */
    @Override
    public String description() {
        return "检索企业私有知识库（员工手册、产品手册、运维规范等内部文档）。"
                + "涉及公司制度、产品定价、运维流程、请假加班等内部问题时使用。参数 query 为检索语句。";
    }

    /** 参数 schema */
    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("query", Map.of("type", "string",
                "description", "用于知识库检索的查询语句（独立完整的问题）"));
        return props;
    }

    /**
     * 执行：混合检索 → 精简 JSON。
     *
     * @param args 模型参数（query）+ 隐藏注入 __visibleDocIds
     * @return 精简 JSON 文本
     */
    @Override
    public String execute(Map<String, Object> args) throws JsonProcessingException {
        String query = String.valueOf(args.getOrDefault("query", ""));
        if (query.isBlank() || "null".equals(query)) {
            return "参数缺失：需要 query。";
        }
        Set<Long> visible = parseVisible(args.get("__visibleDocIds"));

        List<ScoredChunk> hits = retriever.retrieve(query, visible).stream()
                .map(h -> new ScoredChunk(h.docId(), h.chunkIndex(), h.title(), h.content(), h.rrfScore()))
                .toList();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("hitCount", hits.size());
        List<Map<String, Object>> items = new ArrayList<>();
        for (ScoredChunk h : hits) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("docId", h.docId());
            item.put("title", h.title());
            // 摘要：保留 query 命中窗口（P8：固定前缀截断会丢失片段中部证据，如「第三章 请假流程」）
            String snippet = snippet(h.content(), query);
            item.put("snippet", snippet);
            items.add(item);
        }
        result.put("chunks", items);
        if (hits.isEmpty()) {
            result.put("note", "已授权知识库中未命中相关片段，请直接告知用户暂未找到。");
        }
        log.info("[KnowledgeBaseTool] query={} 命中{}片", query, hits.size());
        return mapper.writeValueAsString(result);
    }

    /** 摘要窗口长度（字符）；token 与证据完整性的折中 */
    static final int SNIPPET_LEN = 240;

    /**
     * 生成片段摘要：优先截取命中 query 关键词的窗口（窗口逻辑见 TextSnippet）。
     *
     * @param content 片段全文
     * @param query   检索语句
     * @return 摘要（≤ SNIPPET_LEN + 2 个省略号）
     */
    static String snippet(String content, String query) {
        return TextSnippet.window(content, query, SNIPPET_LEN);
    }

    /**
     * 解析隐藏注入的可见文档集合（ReActLoop 注入，模型不可见此参数）。
     *
     * @param raw args 中的 __visibleDocIds
     * @return docId 集合（解析失败返回空集 = 无权限视角）
     */
    @SuppressWarnings("unchecked")
    private Set<Long> parseVisible(Object raw) {
        Set<Long> out = new HashSet<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Number n) {
                    out.add(n.longValue());
                }
            }
        }
        return out;
    }
}