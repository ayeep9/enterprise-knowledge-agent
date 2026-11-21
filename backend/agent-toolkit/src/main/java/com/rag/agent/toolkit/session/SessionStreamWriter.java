package com.rag.agent.toolkit.session;

import com.rag.agent.toolkit.config.SessionProperties;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ============================================================================
 * P15 流式会话写入策略 SessionStreamWriter
 * ----------------------------------------------------------------------------
 * 门禁④（会话一致性）：
 *   - begin：连接建立后立刻写入本轮 USER 消息（保证用户问题不丢）；
 *   - commit：只有收到 completion 才写入 AI 消息（正常结束）；
 *   - abort：断连/超时/报错一律不写 AI 消息，历史上下文保持干净。
 *
 * 约束：不修改 P13 的 SessionManager / SessionChatMemory（红线：P13 会话 CRUD 只读），
 * 仅组合其公开方法；落库异步化复用 SessionManager.appendAsync（内部复用 approvalExecutor，
 * 不新增线程池）。
 * ============================================================================
 */
public class SessionStreamWriter {

    private static final Logger log = LoggerFactory.getLogger(SessionStreamWriter.class);

    private final SessionManager manager;

    private final SessionProperties properties;

    private final AtomicLong begun = new AtomicLong();

    private final AtomicLong committed = new AtomicLong();

    private final AtomicLong aborted = new AtomicLong();

    /**
     * 构造写入器。
     *
     * @param manager    会话管理器（P13）
     * @param properties 会话配置（开关热读）
     */
    public SessionStreamWriter(SessionManager manager, SessionProperties properties) {
        this.manager = manager;
        this.properties = properties;
    }

    /**
     * 写入本轮用户消息。
     *
     * @param sessionId 会话 ID
     * @param userId    用户
     * @param query     用户问题
     * @return true=已写入；false=会话持久化关闭
     */
    public boolean begin(Long sessionId, String userId, String query) {
        if (!properties.isEnabled()) {
            return false;
        }
        String text = query == null ? "" : query;
        manager.append(sessionId, userId, UserMessage.from(text));
        begun.incrementAndGet();
        log.info("[SessionStream] 写入用户消息 session={} user={} chars={}", sessionId, userId, text.length());
        return true;
    }

    /**
     * 正常完成：写入本轮 AI 回复（唯一写入点）。
     *
     * @param sessionId 会话 ID
     * @param userId    用户
     * @param reply     完整回复
     * @return true=已提交；false=关闭或空回复
     */
    public boolean commit(Long sessionId, String userId, String reply) {
        if (!properties.isEnabled()) {
            return false;
        }
        String text = reply == null ? "" : reply;
        if (text.isBlank()) {
            log.warn("[SessionStream] 回复为空，跳过 AI 消息写入 session={}", sessionId);
            return false;
        }
        AiMessage message = AiMessage.from(text);
        if (properties.isAsyncWrite()) {
            manager.appendAsync(sessionId, userId, message);
        } else {
            manager.append(sessionId, userId, message);
        }
        committed.incrementAndGet();
        log.info("[SessionStream] 流完成写入 AI 消息 session={} user={} chars={} async={}", sessionId, userId,
                text.length(), properties.isAsyncWrite());
        return true;
    }

    /**
     * 中断/失败：不写 AI 消息（仅记录审计由调用方完成）。
     *
     * @param sessionId 会话 ID
     * @param reason    原因
     */
    public void abort(Long sessionId, String reason) {
        aborted.incrementAndGet();
        log.info("[SessionStream] 本轮 AI 回复不写入会话 session={} reason={}", sessionId, reason);
    }

    /**
     * 运行态统计。
     *
     * @return Map
     */
    public Map<String, Object> status() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("enabled", properties.isEnabled());
        map.put("asyncWrite", properties.isAsyncWrite());
        map.put("begun", begun.get());
        map.put("committed", committed.get());
        map.put("aborted", aborted.get());
        return map;
    }
}
