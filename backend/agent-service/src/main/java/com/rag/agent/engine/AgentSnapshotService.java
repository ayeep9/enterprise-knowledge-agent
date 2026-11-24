package com.rag.agent.engine;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.common.entity.AgentSnapshotEntity;
import com.rag.common.repository.AgentSnapshotRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * ============================================================================
 * 会话快照服务 AgentSnapshotService（P26：HITL 挂起 / 恢复的唯一入口）
 * ----------------------------------------------------------------------------
 * 职责：
 *   1. 高危工具触发时冻结「用户问题 + 对话记忆 + 待执行工具 + 审批单」；
 *   2. 审批通过后读取快照续跑（一次成功即置 RESUMED，CAS 防重复续跑）；
 *   3. 审批拒绝时置 REJECTED，释放挂起上下文。
 * 表：rag_agent_snapshot（Flyway V14），按 task_id 唯一。
 */
@Slf4j
@Service
public class AgentSnapshotService {

    /** 待审批（挂起中） */
    public static final String STATUS_PENDING = "PENDING_APPROVAL";
    /** 审批通过并已恢复执行 */
    public static final String STATUS_RESUMED = "RESUMED";
    /** 审批拒绝 */
    public static final String STATUS_REJECTED = "REJECTED";

    private final AgentSnapshotRepository repository;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public AgentSnapshotService(AgentSnapshotRepository repository) {
        this.repository = repository;
    }

    /**
     * 保存（或覆盖）一份挂起快照。
     *
     * @param taskId       任务 ID
     * @param sessionId    会话 ID
     * @param userId       用户 ID
     * @param engine       引擎标识
     * @param query        用户问题
     * @param messages     对话记忆（role/content）
     * @param pendingTool  待审批工具
     * @param pendingArgs  工具参数
     * @param approvalId   审批单 ID
     * @return 已落库快照
     */
    public AgentSnapshotEntity savePending(String taskId, Long sessionId, String userId,
                                           String engine, String query,
                                           List<Map<String, String>> messages,
                                           String pendingTool, Map<String, Object> pendingArgs,
                                           Long approvalId) {
        AgentSnapshotEntity entity = repository.findByTaskId(taskId).orElseGet(AgentSnapshotEntity::new);
        entity.setTaskId(taskId);
        entity.setSessionId(sessionId);
        entity.setUserId(userId);
        entity.setEngine(engine);
        entity.setStatus(STATUS_PENDING);
        entity.setQueryText(query);
        entity.setMessagesJson(toJson(messages));
        entity.setPendingTool(pendingTool);
        entity.setPendingArgs(toJson(pendingArgs));
        entity.setApprovalId(approvalId);
        entity.setResumeCount(0);
        entity.setFinalAnswer(null);
        if (entity.getCreateTime() == null) {
            entity.setCreateTime(LocalDateTime.now());
        }
        entity.setUpdateTime(LocalDateTime.now());
        AgentSnapshotEntity saved = repository.save(entity);
        log.info("[AgentSnapshot] 挂起快照已落库 taskId={}, engine={}, tool={}, approvalId={}",
                taskId, engine, pendingTool, approvalId);
        return saved;
    }

    /** 按 taskId 查询快照。 */
    public Optional<AgentSnapshotEntity> find(String taskId) {
        return repository.findByTaskId(taskId);
    }

    /**
     * 标记恢复成功（CAS：仅 PENDING_APPROVAL → RESUMED，重复续跑返回 false）。
     */
    public boolean markResumed(String taskId, String finalAnswer) {
        int rows = repository.casResume(taskId, STATUS_RESUMED, finalAnswer, LocalDateTime.now());
        if (rows == 0) {
            log.warn("[AgentSnapshot] 快照已恢复或状态不符，忽略重复续跑 taskId={}", taskId);
        }
        return rows > 0;
    }

    /** 标记审批拒绝（PENDING_APPROVAL → REJECTED）。 */
    public boolean markRejected(String taskId) {
        return repository.markRejected(taskId, LocalDateTime.now()) > 0;
    }

    /**
     * 读取快照内的对话记忆。
     *
     * @param entity 快照
     * @return role/content 列表（损坏或为空返回空列表）
     */
    public List<Map<String, String>> readMessages(AgentSnapshotEntity entity) {
        if (entity == null || entity.getMessagesJson() == null || entity.getMessagesJson().isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(entity.getMessagesJson(),
                    new TypeReference<List<Map<String, String>>>() { });
        } catch (Exception e) {
            log.warn("[AgentSnapshot] messages_json 解析失败 taskId={}: {}", entity.getTaskId(), e.getMessage());
            return List.of();
        }
    }

    /** 构造一条对话记忆（role/content）。 */
    public static Map<String, String> message(String role, String content) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", content == null ? "" : content);
        return m;
    }

    /** 安全序列化（失败返回空数组，快照本身不因序列化失败而阻断审批流）。 */
    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value == null ? new ArrayList<>() : value);
        } catch (Exception e) {
            log.warn("[AgentSnapshot] JSON 序列化失败: {}", e.getMessage());
            return "[]";
        }
    }
}
