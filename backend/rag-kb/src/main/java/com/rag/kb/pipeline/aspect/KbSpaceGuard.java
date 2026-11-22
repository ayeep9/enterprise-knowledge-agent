package com.rag.kb.pipeline.aspect;

import com.rag.agent.toolkit.audit.ImportAuditStatus;
import com.rag.common.repository.UserRepository;
import com.rag.kb.audit.ImportAuditPublisher;
import com.rag.kb.entity.KbSpaceEntity;
import com.rag.kb.pipeline.KbAccessDeniedException;
import com.rag.kb.repository.KbSpaceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * ============================================================================
 * 知识库空间守卫 KbSpaceGuard（P17）
 * ----------------------------------------------------------------------------
 * 规则（门禁④）：
 *   1. kbId 为空 → 个人默认空间 kb-{userId}，首次访问自动创建；
 *   2. 空间不存在且 kbId != kb-{userId} → 拒绝（不允许抢占他人命名空间）；
 *   3. 空间存在：owner 或 ADMIN 放行，否则拒绝并写 DENIED 审计。
 * ============================================================================
 */
@Component
public class KbSpaceGuard {

    private static final Logger log = LoggerFactory.getLogger(KbSpaceGuard.class);

    /** 个人默认空间前缀。 */
    public static final String DEFAULT_PREFIX = "kb-";

    private final KbSpaceRepository spaceRepository;

    private final UserRepository userRepository;

    private final ImportAuditPublisher audit;

    /**
     * Spring 构造注入。
     *
     * @param spaceRepository 空间仓库
     * @param userRepository  用户仓库（ADMIN 判定）
     * @param audit           审计发布器
     */
    public KbSpaceGuard(KbSpaceRepository spaceRepository, UserRepository userRepository,
                        ImportAuditPublisher audit) {
        this.spaceRepository = spaceRepository;
        this.userRepository = userRepository;
        this.audit = audit;
    }

    /**
     * 解析个人默认空间 ID。
     *
     * @param kbId   入参（可空）
     * @param userId 当前用户
     * @return 生效 kbId
     */
    public String resolveKbId(String kbId, String userId) {
        if (kbId == null || kbId.isBlank()) {
            return DEFAULT_PREFIX + userId;
        }
        return kbId.trim();
    }

    /**
     * 校验空间归属并返回空间（个人默认空间不存在时自动创建）。
     *
     * @param kbId    知识库 ID（可空）
     * @param userId  当前用户
     * @param traceId 链路 ID（审计）
     * @return 空间实体
     */
    public KbSpaceEntity ensureAccess(String kbId, String userId, String traceId) {
        String resolved = resolveKbId(kbId, userId);
        KbSpaceEntity space = spaceRepository.findById(resolved).orElse(null);
        if (space == null) {
            if (!resolved.equals(DEFAULT_PREFIX + userId)) {
                deny(userId, traceId, null, resolved, "知识库空间不存在或无权访问");
            }
            space = new KbSpaceEntity();
            space.setKbId(resolved);
            space.setName(resolved);
            space.setOwnerId(userId);
            space.setCreatedAt(LocalDateTime.now());
            space = spaceRepository.save(space);
            log.info("[KbImport] 创建个人知识库空间 kbId={} owner={}", resolved, userId);
            return space;
        }
        if (!space.getOwnerId().equals(userId) && !isAdmin(userId)) {
            deny(userId, traceId, null, resolved, "仅空间所有者或管理员可操作该知识库");
        }
        return space;
    }

    /**
     * 校验任务归属（重推/查询场景）。
     *
     * @param ownerId 任务 owner
     * @param userId  当前用户
     * @param traceId 链路 ID
     * @param taskId  任务 ID
     * @param kbId    知识库 ID
     */
    public void ensureTaskOwner(String ownerId, String userId, String traceId, Long taskId, String kbId) {
        if (!ownerId.equals(userId) && !isAdmin(userId)) {
            deny(userId, traceId, taskId, kbId, "无权访问他人的导入任务");
        }
    }

    /** 是否管理员（users.role=ADMIN）。 */
    public boolean isAdmin(String userId) {
        if (userId == null || userId.isBlank()) {
            return false;
        }
        return userRepository.findById(userId)
                .map(u -> "ADMIN".equalsIgnoreCase(u.getRole()))
                .orElse(false);
    }

    /** 拒绝访问：写审计后抛 403 异常。 */
    private void deny(String userId, String traceId, Long taskId, String kbId, String message) {
        log.warn("[KbImport] 越权拦截 user={} kbId={} taskId={}: {}", userId, kbId, taskId, message);
        audit.publish(ImportAuditStatus.DENIED, userId, traceId, taskId, kbId, message, 0L);
        throw new KbAccessDeniedException(message);
    }
}
