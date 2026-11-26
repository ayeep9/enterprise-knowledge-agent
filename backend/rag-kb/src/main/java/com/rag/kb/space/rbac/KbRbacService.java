package com.rag.kb.space.rbac;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.repository.UserRepository;
import com.rag.common.tenant.TenantGuard;
import com.rag.kb.config.KbSpaceProperties;
import com.rag.kb.entity.KbSpaceEntity;
import com.rag.kb.entity.KbSpaceMemberEntity;
import com.rag.kb.pipeline.KbAccessDeniedException;
import com.rag.kb.repository.KbSpaceMemberRepository;
import com.rag.kb.repository.KbSpaceRepository;
import com.rag.kb.space.audit.SpaceAuditEvent;
import com.rag.kb.space.audit.SpaceAuditPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * ============================================================================
 * 空间 RBAC 判定服务 KbRbacService（P19）
 * ----------------------------------------------------------------------------
 * 单一权限入口：P17 导入、P18 回收站/快照、P19 空间/成员/配额全部收敛到这里。
 *
 * 判定顺序（require）：
 *   1. kbId 为空 → 个人默认空间 kb-{userId}；不存在时自动创建（仅限个人空间）；
 *   2. 空间 status=DELETED → 拒绝；
 *   3. 空间 DISABLED 或命中 Nacos 停用白名单 → 写操作拒绝；只读按
 *      ai.kb.space.read-allowed-when-disabled 决定是否放行；
 *   4. ai.kb.space.rbac-enabled=false → 退化为 P18 单 owner 语义（owner 或平台 ADMIN）；
 *   5. 取角色：成员表 → owner 兜底（懒迁移成员行）→ 平台管理员按 ADMIN 旁路；
 *   6. 角色等级不足（READER < EDITOR < ADMIN < OWNER）→ 审计 SPACE_DENIED + 403。
 *
 * 存量兼容：V10 已把 kb_space.owner_id 批量补成 OWNER 成员行；运行期仍会懒迁移，
 * 保证手工造的空间或迁移前创建的空间可用。
 * ============================================================================
 */
@Service
public class KbRbacService {

    private static final Logger log = LoggerFactory.getLogger(KbRbacService.class);

    /** 个人默认空间前缀。 */
    public static final String DEFAULT_PREFIX = "kb-";

    private final KbSpaceRepository spaceRepository;

    private final KbSpaceMemberRepository memberRepository;

    private final UserRepository userRepository;

    private final SpaceAuditPublisher audit;

    private final KbSpaceProperties properties;

    /**
     * Spring 构造注入。
     *
     * @param spaceRepository  空间仓库
     * @param memberRepository 成员仓库
     * @param userRepository   用户仓库（平台管理员判定）
     * @param audit            空间审计
     * @param properties       空间配置
     */
    public KbRbacService(KbSpaceRepository spaceRepository, KbSpaceMemberRepository memberRepository,
                         UserRepository userRepository, SpaceAuditPublisher audit,
                         KbSpaceProperties properties) {
        this.spaceRepository = spaceRepository;
        this.memberRepository = memberRepository;
        this.userRepository = userRepository;
        this.audit = audit;
        this.properties = properties;
    }

    /**
     * 解析生效的 kbId（空值=个人默认空间）。
     *
     * @param kbId   入参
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
     * 查找空间；个人默认空间不存在时创建。
     *
     * @param kbId    空间 ID
     * @param userId  当前用户
     * @param traceId 链路 ID
     * @return 空间实体
     */
    public KbSpaceEntity ensureSpace(String kbId, String userId, String traceId) {
        String resolved = resolveKbId(kbId, userId);
        KbSpaceEntity space = spaceRepository.findById(resolved).orElse(null);
        if (space != null) {
            return space;
        }
        if (!resolved.equals(DEFAULT_PREFIX + userId)) {
            throw new BizException(ErrorCode.SPACE_NOT_FOUND, resolved);
        }
        KbSpaceEntity created = new KbSpaceEntity();
        created.setKbId(resolved);
        created.setName(resolved);
        created.setOwnerId(userId);
        created.setCreatedAt(LocalDateTime.now());
        created.setStatus("ACTIVE");
        created.setUpdatedAt(LocalDateTime.now());
        created = spaceRepository.save(created);
        ensureOwnerMember(created);
        log.info("[KbSpace] 创建个人空间 kbId={} owner={}", resolved, userId);
        return created;
    }

    /**
     * 按 ID 查空间（不存在返回 null）。
     *
     * @param kbId 空间 ID
     * @return 空间或 null
     */
    public KbSpaceEntity findSpace(String kbId) {
        if (kbId == null || kbId.isBlank()) {
            return null;
        }
        return spaceRepository.findById(kbId.trim()).orElse(null);
    }

    /**
     * 解析用户在空间的角色（非成员返回 null）。
     *
     * @param kbId   空间 ID
     * @param userId 用户
     * @return 角色或 null
     */
    public KbRole roleOf(String kbId, String userId) {
        if (kbId == null || userId == null) {
            return null;
        }
        KbSpaceMemberEntity member = memberRepository.findByKbIdAndUserId(kbId, userId).orElse(null);
        if (member != null) {
            KbRole role = KbRole.from(member.getRole());
            if (role != null) {
                return role;
            }
        }
        KbSpaceEntity space = spaceRepository.findById(kbId).orElse(null);
        if (space != null && userId.equals(space.getOwnerId())) {
            ensureOwnerMember(space);
            return KbRole.OWNER;
        }
        if (properties.isAllowPlatformAdmin() && isPlatformAdmin(userId)) {
            return KbRole.ADMIN;
        }
        return null;
    }

    /**
     * 是否平台管理员（users.role=ADMIN）。
     *
     * @param userId 用户
     * @return true=平台管理员
     */
    public boolean isPlatformAdmin(String userId) {
        if (userId == null || userId.isBlank()) {
            return false;
        }
        return userRepository.findById(userId)
                .map(u -> "ADMIN".equalsIgnoreCase(u.getRole()))
                .orElse(false);
    }

    /**
     * 统一权限校验（门禁②④）：校验通过返回空间实体，失败审计 + 403。
     *
     * @param kbId     空间 ID（空=个人默认空间）
     * @param userId   当前用户
     * @param required 最低角色
     * @param write    是否写操作（停用空间拦截）
     * @param action   操作名（日志/审计）
     * @param traceId  链路 ID
     * @return 空间实体
     */
    public KbSpaceEntity require(String kbId, String userId, KbRole required, boolean write,
                                 String action, String traceId) {
        String resolved = resolveKbId(kbId, userId);
        TenantGuard guard = TenantGuard.get();
        if (guard != null) {
            guard.checkKb(resolved);
        }
        KbSpaceEntity space = spaceRepository.findById(resolved).orElse(null);
        if (space == null) {
            if (!resolved.equals(DEFAULT_PREFIX + userId)) {
                deny(userId, traceId, resolved, null, action, "知识库空间不存在或无权访问");
            }
            space = ensureSpace(resolved, userId, traceId);
        }
        if ("DELETED".equals(space.effectiveStatus())) {
            deny(userId, traceId, resolved, null, action, "知识库空间已删除");
        }
        boolean disabled = "DISABLED".equals(space.effectiveStatus()) || properties.disabledByConfig(resolved);
        if (disabled) {
            if (write) {
                deny(userId, traceId, resolved, null, action,
                        "知识库空间已停用，禁止写操作（Nacos ai.kb.space.disabled-spaces 或空间生命周期停用）");
            }
            if (!properties.isReadAllowedWhenDisabled()) {
                deny(userId, traceId, resolved, null, action, "知识库空间已停用，只读检索已关闭");
            }
        }
        KbRole role = properties.isRbacEnabled()
                ? roleOf(resolved, userId)
                : legacyRole(resolved, userId, space);
        if (role == null || !role.atLeast(required)) {
            deny(userId, traceId, resolved, role, action,
                    "角色权限不足：需要 " + required + "，当前 " + (role == null ? "无成员身份" : role));
        }
        log.debug("[KbSpace] 权限通过 user={} kbId={} role={} required={} action={}",
                userId, resolved, role, required, action);
        return space;
    }

    /**
     * 成员管理入口校验（OWNER/ADMIN）。
     *
     * @param kbId    空间 ID
     * @param userId  操作人
     * @param action  操作名
     * @param traceId 链路 ID
     * @return 操作人角色
     */
    public KbRole requireMemberManage(String kbId, String userId, String action, String traceId) {
        KbSpaceEntity space = require(kbId, userId, KbRole.ADMIN, true, action, traceId);
        KbRole role = properties.isRbacEnabled()
                ? roleOf(space.getKbId(), userId)
                : legacyRole(space.getKbId(), userId, space);
        return role == null ? KbRole.ADMIN : role;
    }

    /**
     * 成员列表。
     *
     * @param kbId 空间 ID
     * @return 成员行
     */
    public List<KbSpaceMemberEntity> members(String kbId) {
        return new ArrayList<>(memberRepository.findMembers(kbId));
    }

    /**
     * 新增成员（门禁②）。
     *
     * @param kbId      空间 ID
     * @param target    目标用户
     * @param roleName  角色名（ADMIN/EDITOR/READER）
     * @param operator  操作人
     * @param traceId   链路 ID
     * @return 成员行
     */
    @Transactional
    public KbSpaceMemberEntity addMember(String kbId, String target, String roleName,
                                         String operator, String traceId) {
        KbRole operatorRole = requireMemberManage(kbId, operator, "新增成员", traceId);
        KbRole role = KbRole.from(roleName);
        if (role == null || role == KbRole.OWNER) {
            throw new BizException(ErrorCode.SPACE_MEMBER_INVALID,
                    "角色必须为 ADMIN/EDITOR/READER（OWNER 由空间创建者唯一持有）");
        }
        if (role == KbRole.ADMIN && operatorRole != KbRole.OWNER) {
            deny(operator, traceId, kbId, operatorRole, "新增管理员",
                    "仅空间所有者可授予 ADMIN 角色");
        }
        if (target == null || target.isBlank()) {
            throw new BizException(ErrorCode.SPACE_MEMBER_INVALID, "成员用户 ID 不能为空");
        }
        String targetUser = target.trim();
        if (memberRepository.findByKbIdAndUserId(kbId, targetUser).isPresent()) {
            throw new BizException(ErrorCode.SPACE_MEMBER_INVALID, "用户已是空间成员: " + targetUser);
        }
        LocalDateTime now = LocalDateTime.now();
        KbSpaceMemberEntity member = new KbSpaceMemberEntity();
        member.setKbId(kbId);
        member.setUserId(targetUser);
        member.setRole(role.name());
        member.setGrantedBy(operator);
        member.setCreatedAt(now);
        member.setUpdatedAt(now);
        member = memberRepository.save(member);
        audit.publish(SpaceAuditEvent.MEMBER_ADDED, operator, traceId, kbId, operatorRole.name(), targetUser,
                "新增成员 role=" + role.name());
        log.info("[KbSpace] 新增成员 kbId={} user={} role={} by={}", kbId, targetUser, role, operator);
        return member;
    }

    /**
     * 移除成员。
     *
     * @param kbId     空间 ID
     * @param target   目标用户
     * @param operator 操作人
     * @param traceId  链路 ID
     */
    @Transactional
    public void removeMember(String kbId, String target, String operator, String traceId) {
        KbRole operatorRole = requireMemberManage(kbId, operator, "移除成员", traceId);
        KbSpaceMemberEntity member = memberRepository.findByKbIdAndUserId(kbId, target)
                .orElseThrow(() -> new BizException(ErrorCode.SPACE_MEMBER_INVALID, "成员不存在: " + target));
        KbRole targetRole = KbRole.from(member.getRole());
        if (targetRole == KbRole.OWNER) {
            throw new BizException(ErrorCode.SPACE_MEMBER_INVALID, "空间所有者不可移除");
        }
        if (targetRole == KbRole.ADMIN && operatorRole != KbRole.OWNER) {
            deny(operator, traceId, kbId, operatorRole, "移除管理员", "仅空间所有者可移除 ADMIN 角色");
        }
        memberRepository.deleteByKbIdAndUserId(kbId, target);
        audit.publish(SpaceAuditEvent.MEMBER_REMOVED, operator, traceId, kbId, operatorRole.name(), target,
                "移除成员 role=" + (targetRole == null ? "UNKNOWN" : targetRole.name()));
        log.info("[KbSpace] 移除成员 kbId={} user={} by={}", kbId, target, operator);
    }

    /**
     * 变更成员角色。
     *
     * @param kbId     空间 ID
     * @param target   目标用户
     * @param roleName 新角色（ADMIN/EDITOR/READER）
     * @param operator 操作人
     * @param traceId  链路 ID
     * @return 成员行
     */
    @Transactional
    public KbSpaceMemberEntity changeRole(String kbId, String target, String roleName,
                                          String operator, String traceId) {
        KbRole operatorRole = requireMemberManage(kbId, operator, "变更角色", traceId);
        KbRole role = KbRole.from(roleName);
        if (role == null || role == KbRole.OWNER) {
            throw new BizException(ErrorCode.SPACE_MEMBER_INVALID, "目标角色必须为 ADMIN/EDITOR/READER");
        }
        if (role == KbRole.ADMIN && operatorRole != KbRole.OWNER) {
            deny(operator, traceId, kbId, operatorRole, "变更角色", "仅空间所有者可授予 ADMIN 角色");
        }
        KbSpaceMemberEntity member = memberRepository.findByKbIdAndUserId(kbId, target)
                .orElseThrow(() -> new BizException(ErrorCode.SPACE_MEMBER_INVALID, "成员不存在: " + target));
        KbRole old = KbRole.from(member.getRole());
        if (old == KbRole.OWNER) {
            throw new BizException(ErrorCode.SPACE_MEMBER_INVALID, "空间所有者角色不可变更");
        }
        if (old == KbRole.ADMIN && operatorRole != KbRole.OWNER) {
            deny(operator, traceId, kbId, operatorRole, "变更角色", "仅空间所有者可变更 ADMIN 角色");
        }
        member.setRole(role.name());
        member.setUpdatedAt(LocalDateTime.now());
        member = memberRepository.save(member);
        audit.publish(SpaceAuditEvent.ROLE_CHANGED, operator, traceId, kbId, operatorRole.name(), target,
                "角色 " + (old == null ? "UNKNOWN" : old.name()) + " -> " + role.name());
        log.info("[KbSpace] 角色变更 kbId={} user={} {} -> {} by={}", kbId, target, old, role, operator);
        return member;
    }

    /**
     * 存量迁移：为缺少 OWNER 成员行的空间补登记（启动/巡检调用）。
     *
     * @return 迁移数量
     */
    @Transactional
    public int migrateOwnerMembers() {
        int migrated = 0;
        for (KbSpaceEntity space : spaceRepository.findAll()) {
            if (memberRepository.findByKbIdAndUserId(space.getKbId(), space.getOwnerId()).isEmpty()) {
                ensureOwnerMember(space);
                migrated++;
            }
        }
        if (migrated > 0) {
            log.info("[KbSpace] 存量 owner 迁移完成 count={}", migrated);
        }
        return migrated;
    }

    /** 懒迁移 owner 成员行（幂等，唯一键冲突忽略）。 */
    private void ensureOwnerMember(KbSpaceEntity space) {
        String kbId = space.getKbId();
        String owner = space.getOwnerId();
        if (kbId == null || owner == null) {
            return;
        }
        if (memberRepository.findByKbIdAndUserId(kbId, owner).isPresent()) {
            return;
        }
        KbSpaceMemberEntity member = new KbSpaceMemberEntity();
        member.setKbId(kbId);
        member.setUserId(owner);
        member.setRole(KbRole.OWNER.name());
        member.setGrantedBy(owner);
        member.setCreatedAt(LocalDateTime.now());
        member.setUpdatedAt(LocalDateTime.now());
        try {
            memberRepository.save(member);
            audit.publish(SpaceAuditEvent.OWNER_MIGRATED, owner, null, kbId, KbRole.OWNER.name(), owner,
                    "存量 owner 自动迁移为 OWNER 角色");
            log.info("[KbSpace] 存量 owner 迁移 kbId={} owner={}", kbId, owner);
        } catch (DataIntegrityViolationException e) {
            log.debug("[KbSpace] owner 成员行已存在（并发迁移）kbId={} owner={}", kbId, owner);
        }
    }

    /** 关闭 RBAC 时的单 owner 语义（P18 兼容）。 */
    private KbRole legacyRole(String kbId, String userId, KbSpaceEntity space) {
        if (space != null && userId != null && userId.equals(space.getOwnerId())) {
            return KbRole.OWNER;
        }
        if (properties.isAllowPlatformAdmin() && isPlatformAdmin(userId)) {
            return KbRole.ADMIN;
        }
        return null;
    }

    /** 拒绝：审计 SPACE_DENIED + 抛 403。 */
    private void deny(String userId, String traceId, String kbId, KbRole role, String action, String reason) {
        log.warn("[KbSpace] 越权拦截 user={} kbId={} role={} action={}: {}",
                userId, kbId, role, action, reason);
        audit.publish(SpaceAuditEvent.SPACE_DENIED, userId, traceId, kbId,
                role == null ? null : role.name(), action, reason);
        throw new KbAccessDeniedException(reason);
    }

    /**
     * 生成新空间 ID（kb-{user}-{6 位随机十六进制}）。
     *
     * @param userId 所有者
     * @return 空间 ID
     */
    public String newSpaceId(String userId) {
        String safe = userId == null ? "anon" : userId.replaceAll("[^A-Za-z0-9_-]", "_");
        if (safe.length() > 40) {
            safe = safe.substring(0, 40);
        }
        return DEFAULT_PREFIX + safe + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
    }
}
