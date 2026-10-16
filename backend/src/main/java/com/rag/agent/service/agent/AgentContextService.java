package com.rag.agent.service.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;

/**
 * ============================================================================
 * Agent 上下文持久化服务 AgentContextService（契约 §6：agent:ctx:{taskId}）
 * ----------------------------------------------------------------------------
 * 职责：AgentContext 的 Redis 读写，支撑「步骤可中断、可恢复、可回溯」。
 *
 * 演示代码（Demo）：整对象 JSON 覆盖写 + 24h TTL；
 * 生产推荐写法（Prod）：事件流追加写、Redis 不可用降级为 MySQL agent_task 表。
 */
@Slf4j
@Component
public class AgentContextService {

    /** Redis key 前缀（契约冻结） */
    private static final String KEY_PREFIX = "agent:ctx:";

    /** Redis 操作模板 */
    private final StringRedisTemplate redis;

    /** JSON 序列化 */
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Spring 构造注入。
     *
     * @param redis StringRedisTemplate
     */
    public AgentContextService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * 保存上下文（覆盖写，24h TTL）。
     *
     * @param ctx Agent 上下文
     */
    public void save(AgentContext ctx) {
        try {
            redis.opsForValue().set(key(ctx.getTaskId()), mapper.writeValueAsString(ctx),
                    Duration.ofHours(24));
        } catch (Exception e) {
            // 演示代码：Redis 故障不阻断主流程，仅告警（上下文内存中仍在）
            log.warn("[AgentContextService] 保存失败 taskId={}: {}", ctx.getTaskId(), e.getMessage());
        }
    }

    /**
     * 加载上下文（恢复续跑用）。
     *
     * @param taskId 任务 ID
     * @return 上下文（不存在为 empty）
     */
    public Optional<AgentContext> load(String taskId) {
        try {
            String raw = redis.opsForValue().get(key(taskId));
            if (raw == null) {
                return Optional.empty();
            }
            return Optional.of(mapper.readValue(raw, AgentContext.class));
        } catch (Exception e) {
            log.warn("[AgentContextService] 加载失败 taskId={}: {}", taskId, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 任务结束清理。
     *
     * @param taskId 任务 ID
     */
    public void delete(String taskId) {
        try {
            redis.delete(key(taskId));
        } catch (Exception e) {
            log.warn("[AgentContextService] 删除失败 taskId={}: {}", taskId, e.getMessage());
        }
    }

    /**
     * 拼 key。
     *
     * @param taskId 任务 ID
     * @return agent:ctx:{taskId}
     */
    private String key(String taskId) {
        return KEY_PREFIX + taskId;
    }
}
