package com.rag.agent.service.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.agent.entity.ChatMessageEntity;
import com.rag.agent.service.llm.ModelGateway;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 * 查询改写器 QueryAnalyzer（P2：LLM 查询改写，仅对 RAG 意图生效）
 * ----------------------------------------------------------------------------
 * 职责：
 *   结合会话历史，把用户最新问题改写为一句「独立、自包含、适合知识库检索」的
 *   查询（补全指代，如「那它的定价呢」→「产品的企业版定价是多少」）。
 *
 * 演示代码（Demo）：输出强制 JSON {rewritten_query}，解析失败即回退原问题（容错优先）；
 * 生产推荐写法（Prod）：改写结果与原始查询都写召回缓存 key 的一部分、
 *   改写失败率监控、与用户确认改写结果可点选撤销。
 */
@Slf4j
@Component
public class QueryAnalyzer {

    /** LLM 网关 */
    private final ModelGateway gateway;

    /** JSON 解析 */
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Spring 构造注入。
     *
     * @param gateway LLM 网关
     */
    public QueryAnalyzer(ModelGateway gateway) {
        this.gateway = gateway;
    }

    /**
     * 改写查询（失败回退原问题，绝不阻断主链路）。
     *
     * @param original 原始问题
     * @param history  会话近期历史（正序）
     * @return 改写后查询；任何异常返回 original
     */
    public String rewrite(String original, List<ChatMessageEntity> history) {
        try {
            List<ModelGateway.ChatMessage> msgs = new ArrayList<>();
            msgs.add(new ModelGateway.ChatMessage("system",
                    "你是查询改写器。结合会话历史，把用户最新问题改写为一句独立、自包含、"
                            + "适合知识库检索的中文查询（补全指代、删除语气词）。"
                            + "只输出 JSON：{\"rewritten_query\":\"改写结果\"}，不要输出其他内容。"));
            if (history != null) {
                for (ChatMessageEntity m : history) {
                    msgs.add(new ModelGateway.ChatMessage(m.getRole(), m.getContent()));
                }
            }
            msgs.add(new ModelGateway.ChatMessage("user", original));

            String out = gateway.chat(msgs).answer();
            String rewritten = extract(out);
            if (rewritten == null || rewritten.isBlank()) {
                log.info("[QueryAnalyzer] 改写结果为空，回退原问题: {}", original);
                return original;
            }
            log.info("[QueryAnalyzer] 改写: [{}] -> [{}]", original, rewritten);
            return rewritten;
        } catch (Exception e) {
            // 演示代码：LLM 不可用时静默回退，不影响问答主链路
            log.warn("[QueryAnalyzer] 改写异常，回退原问题: {}", e.getMessage());
            return original;
        }
    }

    /**
     * 从模型输出中提取 rewritten_query（容忍 ```json 包裹/多余文本）。
     *
     * @param raw 模型原始输出
     * @return 改写结果；提取失败返回 null
     */
    private String extract(String raw) {
        if (raw == null) {
            return null;
        }
        int s = raw.indexOf('{');
        int e = raw.lastIndexOf('}');
        if (s < 0 || e <= s) {
            return null;
        }
        try {
            JsonNode node = mapper.readTree(raw.substring(s, e + 1));
            JsonNode rw = node.get("rewritten_query");
            return rw == null ? null : rw.asText();
        } catch (Exception ex) {
            log.warn("[QueryAnalyzer] JSON 提取失败: {}", raw);
            return null;
        }
    }
}
