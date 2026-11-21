package com.rag.bridge.langchain4j.demo;

import com.rag.bridge.langchain4j.config.BridgeProperties;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ============================================================================
 * P10 交付物 5：Agent 示例链（LangChain4j 上层编排 + 桥接模型 + 现有检索结果）
 * ----------------------------------------------------------------------------
 * 演示“上移编排、下移模型”的分层：
 *   - LangChain4j 负责：System Prompt 模板、ChatMemory 多轮记忆、检索片段拼装；
 *   - Spring AI 负责：实际模型调用（经桥接适配器），温度/窗口等参数由 Nacos 托管。
 *
 * 说明：这是能力演示链，不替代既有 RagSubAgent 业务编排；RAG 主链路（检索/重排/去重）
 * 完全未改动，本类只读取外部传入的检索片段。
 * ============================================================================
 */
public class BridgeAgentDemo {

    private static final Logger log = LoggerFactory.getLogger(BridgeAgentDemo.class);

    private static final String SYSTEM_PROMPT = """
            你是企业私有知识库助手。回答要求：
            1. 仅依据【检索片段】作答，片段没有的信息直接说明“知识库暂未收录”，不得编造；
            2. 回答使用中文，先给结论再给依据，必要时引用片段编号；
            3. 涉及审批、删除等高危操作时提示用户走审批流程。""";

    private static final String CHUNK_SEPARATOR = "\n---\n";

    private final ChatModel chatModel;
    private final BridgeProperties properties;
    private final Map<String, ChatMemory> memories = new ConcurrentHashMap<>();

    public BridgeAgentDemo(ChatModel chatModel, BridgeProperties properties) {
        this.chatModel = chatModel;
        this.properties = properties;
    }

    /**
     * 执行一次示例问答。
     *
     * @param sessionId 会话标识（空则用 default，隔离多轮记忆）
     * @param question  用户问题
     * @param chunks    现有检索链返回的片段文本（可为空）
     */
    public DemoAnswer answer(String sessionId, String question, List<String> chunks) {
        String sid = sessionId == null || sessionId.isBlank() ? "bridge-demo" : sessionId.trim();
        String safeQuestion = question == null ? "" : question;
        String context = buildContext(chunks);

        ChatMemory memory = memories.computeIfAbsent(sid, key ->
                MessageWindowChatMemory.withMaxMessages(Math.max(2, properties.getDemo().getMaxMemoryMessages())));
        if (memory.messages().isEmpty()) {
            String system = context.isBlank()
                    ? SYSTEM_PROMPT
                    : SYSTEM_PROMPT + "\n\n【检索片段】\n" + context;
            memory.add(SystemMessage.from(system));
        }
        memory.add(UserMessage.from(safeQuestion));

        long start = System.currentTimeMillis();
        ChatResponse response = chatModel.chat(memory.messages());
        long costMs = System.currentTimeMillis() - start;

        String answer = response.aiMessage() == null || response.aiMessage().text() == null
                ? "" : response.aiMessage().text();
        memory.add(AiMessage.from(answer));
        log.info("[BridgeDemo] session={} chunks={} contextChars={} answerChars={} cost={}ms model={}",
                sid, chunks == null ? 0 : chunks.size(), context.length(), answer.length(), costMs,
                properties.getModel().getName());
        return new DemoAnswer(sid, safeQuestion, chunks == null ? 0 : chunks.size(),
                context.length(), answer, costMs, response.tokenUsage());
    }

    /** 清空全部会话记忆（运维/单测用）。 */
    public void clearMemories() {
        int cleared = memories.size();
        memories.clear();
        log.info("[BridgeDemo] 已清空 {} 个会话的 ChatMemory", cleared);
    }

    /** 当前活跃会话数。 */
    public int sessionCount() {
        return memories.size();
    }

    private String buildContext(List<String> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        int limit = Math.max(0, properties.getDemo().getMaxContextChars());
        for (String chunk : chunks) {
            if (chunk == null || chunk.isBlank()) {
                continue;
            }
            if (builder.length() >= limit) {
                break;
            }
            if (builder.length() > 0) {
                builder.append(CHUNK_SEPARATOR);
            }
            int remain = limit - builder.length();
            builder.append(chunk.length() <= remain ? chunk : chunk.substring(0, Math.max(0, remain)));
        }
        return builder.toString();
    }

    /** 示例链结果（含耗时与 token 用量，便于门禁核验）。 */
    public record DemoAnswer(String sessionId,
                             String question,
                             int chunkCount,
                             int contextChars,
                             String answer,
                             long costMs,
                             TokenUsage tokenUsage) {
    }
}
