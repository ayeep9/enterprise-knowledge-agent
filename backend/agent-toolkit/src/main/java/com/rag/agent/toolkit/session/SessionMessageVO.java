package com.rag.agent.toolkit.session;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageDeserializer;
import dev.langchain4j.data.message.ChatMessageType;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;

import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 会话消息视图 SessionMessageVO（P13）。
 * content 为 LangChain4j 官方 JSON 序列化；text 为解密后的纯文本（便于前端展示）。
 *
 * @param id         主键
 * @param seq        顺序号
 * @param role       消息类型
 * @param compressed 是否已被折叠进摘要
 * @param charCount  字符数
 * @param text       纯文本（解析失败为 null）
 * @param content    ChatMessage JSON
 * @param createTime 写入时间（yyyy-MM-dd HH:mm:ss）
 */
public record SessionMessageVO(Long id, int seq, String role, boolean compressed, int charCount,
                               String text, String content, String createTime) {

    /** 时间格式化（接口稳定输出）。 */
    public static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * 实体 → VO。
     *
     * @param e 实体
     * @return 视图
     */
    public static SessionMessageVO from(SessionMessageEntity e) {
        return new SessionMessageVO(e.getId(), e.getSeq(), e.getRole(), e.isCompressed(), e.getCharCount(),
                extractText(e.getContent()), e.getContent(),
                e.getCreatedAt() == null ? null : TIME_FORMAT.format(e.getCreatedAt()));
    }

    /**
     * 批量转换。
     *
     * @param list 实体列表
     * @return 视图列表
     */
    public static List<SessionMessageVO> from(List<SessionMessageEntity> list) {
        return list.stream().map(SessionMessageVO::from).toList();
    }

    /**
     * 从 ChatMessage JSON 提取纯文本。
     *
     * @param json 序列化内容
     * @return 纯文本；解析失败返回 null（不阻断接口）
     */
    public static String extractText(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            ChatMessage message = ChatMessageDeserializer.messageFromJson(json);
            if (message instanceof UserMessage user) {
                return user.singleText();
            }
            if (message instanceof AiMessage ai) {
                return ai.text();
            }
            if (message instanceof SystemMessage system) {
                return system.text();
            }
            if (message instanceof ToolExecutionResultMessage tool) {
                return tool.text();
            }
            return message == null ? null : message.type().name();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * 类型名（用于过滤）。
     *
     * @param type 消息类型
     * @return 名称
     */
    public static String roleOf(ChatMessageType type) {
        return type == null ? "UNKNOWN" : type.name();
    }
}
