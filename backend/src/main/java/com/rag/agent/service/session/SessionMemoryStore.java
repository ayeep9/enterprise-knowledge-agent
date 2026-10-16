package com.rag.agent.service.session;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.agent.config.AgentProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 * 会话记忆存储 SessionMemoryStore（契约 §6 Redis key：session:{sessionId}:recent）
 * ----------------------------------------------------------------------------
 * 双写策略（演示简化）：
 *   - Redis list 存最近 N 条消息（LLM 拼上下文时直接读，快）；
 *   - MySQL chat_messages 存全量（历史回查）。
 *
 * 演示代码（Demo）：
 *   - 最近窗口截断 + 无限期保留（未设 TTL）；
 * 生产推荐写法（Prod）：
 *   - 老会话 Redis key 设 TTL 自然淘汰、超长历史做摘要压缩（MessageTruncator，P2）、
 *   - Redis 不可用时降级直读 MySQL 并打告警。
 */
@Slf4j
@Component
public class SessionMemoryStore {

    /** Redis key 前缀（契约冻结） */
    private static final String KEY_PREFIX = "session:";

    private static final String KEY_SUFFIX = ":recent";

    /** Redis 操作模板 */
    private final StringRedisTemplate redis;

    /** JSON 序列化 */
    private final ObjectMapper mapper = new ObjectMapper();

    /** 窗口大小 */
    private final int window;

    /**
     * Spring 构造注入。
     *
     * @param redis StringRedisTemplate
     * @param props Agent 参数（窗口大小）
     */
    public SessionMemoryStore(StringRedisTemplate redis, AgentProperties props) {
        this.redis = redis;
        this.window = props.getSessionRecentWindow();
    }

    /**
     * 记录一条消息到 Redis 近期窗口。
     *
     * @param sessionId 会话 ID
     * @param role      user/assistant
     * @param content   消息正文
     */
    public void appendRecent(Long sessionId, String role, String content) {
        String key = key(sessionId);
        try {
            String json = mapper.writeValueAsString(new RedisMessage(role, content));
            // 右进左出：保留最近 window 条
            redis.opsForList().rightPush(key, json);
            redis.opsForList().trim(key, -window, -1);
            // 演示：7 天过期，避免冷会话堆积
            redis.expire(key, Duration.ofDays(7));
        } catch (JsonProcessingException e) {
            log.warn("[SessionMemoryStore] 消息序列化失败, sessionId={}", sessionId, e);
        }
    }

    /**
     * 读取近期窗口消息（按时间正序）。
     *
     * @param sessionId 会话 ID
     * @return 消息列表（Redis 不可用时返回空列表，降级由调用方处理）
     */
    public List<RedisMessage> recent(Long sessionId) {
        List<String> raw;
        try {
            raw = redis.opsForList().range(key(sessionId), 0, -1);
        } catch (Exception e) {
            log.warn("[SessionMemoryStore] 读取 Redis 失败, sessionId={}, 降级为空窗口", sessionId);
            return new ArrayList<>();
        }
        List<RedisMessage> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        for (String s : raw) {
            try {
                out.add(mapper.readValue(s, RedisMessage.class));
            } catch (JsonProcessingException e) {
                log.warn("[SessionMemoryStore] 反序列化跳过一条: {}", s, e);
            }
        }
        return out;
    }

    /**
     * 会话删除时清理 Redis key。
     *
     * @param sessionId 会话 ID
     */
    public void clear(Long sessionId) {
        try {
            redis.delete(key(sessionId));
        } catch (Exception e) {
            log.warn("[SessionMemoryStore] 删除 Redis key 失败, sessionId={}", sessionId);
        }
    }

    /**
     * 拼 key。
     *
     * @param sessionId 会话 ID
     * @return session:{id}:recent
     */
    private String key(Long sessionId) {
        return KEY_PREFIX + sessionId + KEY_SUFFIX;
    }

    /**
     * Redis 中存储的消息条目。
     *
     * @param role    角色
     * @param content 正文
     */
    public record RedisMessage(String role, String content) {
    }
}
