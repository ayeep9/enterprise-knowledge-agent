package com.rag.kb.space;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.repository.DocumentRepository;
import com.rag.kb.config.KbSpaceProperties;
import com.rag.kb.entity.KbSpaceEntity;
import com.rag.kb.entity.KbSpaceMemberEntity;
import com.rag.kb.repository.KbSpaceMemberRepository;
import com.rag.kb.repository.KbSpaceRepository;
import com.rag.kb.retrieval.cache.event.CacheInvalidationPublisher;
import com.rag.kb.space.aspect.RequireKbRole;
import com.rag.kb.space.audit.SpaceAuditEvent;
import com.rag.kb.space.audit.SpaceAuditPublisher;
import com.rag.kb.space.rbac.KbRbacService;
import com.rag.kb.space.rbac.KbRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 知识库空间生命周期服务 KbSpaceService（P19）
 * ----------------------------------------------------------------------------
 * 创建 / 编辑 / 停用 / 启用 / 软删除（门禁①），所有写入口经 @RequireKbRole 切面
 * 做 RBAC 判定（门禁②④）：
 *   创建        任意登录用户（自动成为 OWNER）
 *   编辑/停用/启用/配额  ADMIN 及以上
 *   软删除      OWNER（且空间内无未删除文档，否则 SPACE_DELETE_BLOCKED=2015）
 * 软删除语义：status=DELETED + deletedAt/deletedBy，不物理删除；该空间已进回收站的
 * 文档保留在回收站，由 P18 的 TTL 清理或人工 purge 最终收敛，向量与对象不被即时清除。
 * ============================================================================
 */
@Service
public class KbSpaceService {

    private static final Logger log = LoggerFactory.getLogger(KbSpaceService.class);

    private final KbSpaceRepository spaceRepository;

    private final KbSpaceMemberRepository memberRepository;

    private final KbRbacService rbac;

    private final KbQuotaService quotaService;

    private final KbSpaceProperties properties;

    private final SpaceAuditPublisher audit;

    private final DocumentRepository documentRepository;

    /** P20：检索缓存失效发布器（可选注入；停用/删除空间时批量清空该空间缓存）。 */
    private CacheInvalidationPublisher cacheInvalidationPublisher;

    /**
     * P20：缓存失效发布器 setter 注入（保持 P19 构造器签名与既有单测不变）。
     *
     * @param publisher 缓存失效发布器
     */
    @Autowired(required = false)
    public void setCacheInvalidationPublisher(CacheInvalidationPublisher publisher) {
        this.cacheInvalidationPublisher = publisher;
    }

    /**
     * P20：空间级缓存失效（停用/软删空间 → 该空间全部检索缓存失效）。
     *
     * @param kbId   空间 ID
     * @param reason 失效原因
     */
    private void invalidateSpaceCache(String kbId, String reason) {
        if (cacheInvalidationPublisher == null || kbId == null || kbId.isBlank()) {
            return;
        }
        try {
            cacheInvalidationPublisher.publishScope(kbId, reason, "kb-space");
        } catch (Exception e) {
            log.warn("[RetrievalCache] 空间级失效发布失败（不影响业务） kbId={} err={}", kbId, e.getMessage());
        }
    }

    /**
     * Spring 构造注入。
     *
     * @param spaceRepository    空间仓库
     * @param memberRepository   成员仓库
     * @param rbac               RBAC 服务
     * @param quotaService       配额服务
     * @param properties         空间配置
     * @param audit              空间审计
     * @param documentRepository 文档仓库（删除前置校验）
     */
    public KbSpaceService(KbSpaceRepository spaceRepository, KbSpaceMemberRepository memberRepository,
                          KbRbacService rbac, KbQuotaService quotaService, KbSpaceProperties properties,
                          SpaceAuditPublisher audit, DocumentRepository documentRepository) {
        this.spaceRepository = spaceRepository;
        this.memberRepository = memberRepository;
        this.rbac = rbac;
        this.quotaService = quotaService;
        this.properties = properties;
        this.audit = audit;
        this.documentRepository = documentRepository;
    }

    /**
     * 创建空间（创建者自动成为 OWNER）。
     *
     * @param name        空间名称
     * @param description 描述
     * @param userId      创建者
     * @param traceId     链路 ID
     * @return 空间视图
     */
    @Transactional
    public Map<String, Object> create(String name, String description, String userId, String traceId) {
        if (name == null || name.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "空间名称不能为空");
        }
        String kbId = rbac.newSpaceId(userId);
        LocalDateTime now = LocalDateTime.now();
        KbSpaceEntity space = new KbSpaceEntity();
        space.setKbId(kbId);
        space.setName(name.trim());
        space.setDescription(description);
        space.setOwnerId(userId);
        space.setStatus("ACTIVE");
        space.setCreatedAt(now);
        space.setUpdatedAt(now);
        space = spaceRepository.save(space);
        rbac.ensureSpace(kbId, userId, traceId);
        audit.publish(SpaceAuditEvent.SPACE_CREATED, userId, traceId, kbId, KbRole.OWNER.name(), name,
                "创建空间 name=" + space.getName());
        log.info("[KbSpace] 空间创建 kbId={} name={} owner={}", kbId, space.getName(), userId);
        return view(space, KbRole.OWNER);
    }

    /**
     * 我可见的空间列表（成员行 ∪ 自有空间，已删除的不返回）。
     *
     * @param userId 当前用户
     * @return 空间视图列表
     */
    public List<Map<String, Object>> list(String userId) {
        Map<String, KbSpaceEntity> spaces = new LinkedHashMap<>();
        for (KbSpaceMemberEntity member : memberRepository.findByUserId(userId)) {
            spaceRepository.findById(member.getKbId())
                    .filter(s -> !"DELETED".equals(s.effectiveStatus()))
                    .ifPresent(s -> spaces.put(s.getKbId(), s));
        }
        for (KbSpaceEntity owned : spaceRepository.findByOwnerIdOrderByCreatedAtAsc(userId)) {
            if (!"DELETED".equals(owned.effectiveStatus())) {
                spaces.putIfAbsent(owned.getKbId(), owned);
            }
        }
        List<Map<String, Object>> list = new ArrayList<>();
        for (KbSpaceEntity space : spaces.values()) {
            KbRole role = rbac.roleOf(space.getKbId(), userId);
            list.add(view(space, role));
        }
        return list;
    }

    /**
     * 空间详情（READER 及以上）。
     *
     * @param kbId    空间 ID（可空=个人默认空间）
     * @param userId  当前用户
     * @param traceId 链路 ID
     * @return 空间视图
     */
    @RequireKbRole(value = KbRole.READER, write = false, action = "查看空间")
    public Map<String, Object> get(String kbId, String userId, String traceId) {
        KbSpaceEntity space = rbac.require(kbId, userId, KbRole.READER, false, "查看空间", traceId);
        return view(space, rbac.roleOf(space.getKbId(), userId));
    }

    /**
     * 编辑空间基础信息（ADMIN 及以上）。
     *
     * @param kbId        空间 ID
     * @param name        新名称（null=不变）
     * @param description 新描述（null=不变）
     * @param userId      操作人
     * @param traceId     链路 ID
     * @return 空间视图
     */
    @Transactional
    @RequireKbRole(value = KbRole.ADMIN, write = true, action = "编辑空间")
    public Map<String, Object> update(String kbId, String name, String description, String userId, String traceId) {
        KbSpaceEntity space = rbac.require(kbId, userId, KbRole.ADMIN, true, "编辑空间", traceId);
        if (name != null && !name.isBlank()) {
            space.setName(name.trim());
        }
        if (description != null) {
            space.setDescription(description);
        }
        space.setUpdatedAt(LocalDateTime.now());
        space = spaceRepository.save(space);
        audit.publish(SpaceAuditEvent.SPACE_UPDATED, userId, traceId, space.getKbId(), rbac.roleOf(space.getKbId(), userId).name(),
                space.getName(), "更新空间信息 name=" + space.getName());
        log.info("[KbSpace] 空间更新 kbId={} by={}", space.getKbId(), userId);
        return view(space, rbac.roleOf(space.getKbId(), userId));
    }

    /**
     * 停用空间（ADMIN 及以上）：停用后写操作全部拦截。
     *
     * @param kbId    空间 ID
     * @param userId  操作人
     * @param traceId 链路 ID
     * @return 空间视图
     */
    @Transactional
    @RequireKbRole(value = KbRole.ADMIN, write = true, action = "停用空间")
    public Map<String, Object> disable(String kbId, String userId, String traceId) {
        KbSpaceEntity space = rbac.require(kbId, userId, KbRole.ADMIN, true, "停用空间", traceId);
        String previous = space.effectiveStatus();
        space.setStatus("DISABLED");
        space.setUpdatedAt(LocalDateTime.now());
        space = spaceRepository.save(space);
        audit.publish(SpaceAuditEvent.SPACE_DISABLED, userId, traceId, space.getKbId(),
                rbac.roleOf(space.getKbId(), userId).name(), space.getName(), "状态 " + previous + " -> DISABLED");
        log.info("[KbSpace] 空间停用 kbId={} by={}", space.getKbId(), userId);
        invalidateSpaceCache(space.getKbId(), "SPACE_DISABLED");
        return view(space, rbac.roleOf(space.getKbId(), userId));
    }

    /**
     * 启用空间（ADMIN 及以上；停用态下按只读开关放行校验）。
     *
     * @param kbId    空间 ID
     * @param userId  操作人
     * @param traceId 链路 ID
     * @return 空间视图
     */
    @Transactional
    @RequireKbRole(value = KbRole.ADMIN, write = false, action = "启用空间")
    public Map<String, Object> enable(String kbId, String userId, String traceId) {
        KbSpaceEntity space = rbac.require(kbId, userId, KbRole.ADMIN, false, "启用空间", traceId);
        String previous = space.effectiveStatus();
        space.setStatus("ACTIVE");
        space.setUpdatedAt(LocalDateTime.now());
        space.setDeletedAt(null);
        space.setDeletedBy(null);
        space = spaceRepository.save(space);
        audit.publish(SpaceAuditEvent.SPACE_ENABLED, userId, traceId, space.getKbId(),
                rbac.roleOf(space.getKbId(), userId).name(), space.getName(), "状态 " + previous + " -> ACTIVE");
        log.info("[KbSpace] 空间启用 kbId={} by={}", space.getKbId(), userId);
        return view(space, rbac.roleOf(space.getKbId(), userId));
    }

    /**
     * 软删除空间（仅 OWNER；空间内存在未删除文档时禁止，硬约束 5）。
     *
     * @param kbId    空间 ID
     * @param userId  操作人
     * @param traceId 链路 ID
     * @return 空间视图
     */
    @Transactional
    @RequireKbRole(value = KbRole.OWNER, write = true, action = "删除空间")
    public Map<String, Object> delete(String kbId, String userId, String traceId) {
        KbSpaceEntity space = rbac.require(kbId, userId, KbRole.OWNER, true, "删除空间", traceId);
        long activeDocs = documentRepository.countByKbIdAndDeletedAtIsNull(space.getKbId());
        if (activeDocs > 0) {
            throw new BizException(ErrorCode.SPACE_DELETE_BLOCKED,
                    "空间内存在 " + activeDocs + " 篇未删除文档，禁止删除空间；请先删除或移入回收站后再试");
        }
        space.setStatus("DELETED");
        space.setDeletedAt(LocalDateTime.now());
        space.setDeletedBy(userId);
        space.setUpdatedAt(LocalDateTime.now());
        space = spaceRepository.save(space);
        audit.publish(SpaceAuditEvent.SPACE_DELETED, userId, traceId, space.getKbId(), KbRole.OWNER.name(),
                space.getName(), "空间软删除，回收站文档保留待 TTL 清理");
        log.info("[KbSpace] 空间软删除 kbId={} by={}", space.getKbId(), userId);
        invalidateSpaceCache(space.getKbId(), "SPACE_DELETED");
        return view(space, KbRole.OWNER);
    }

    /**
     * 空间视图（含角色/配额/用量概览）。
     *
     * @param space 空间实体
     * @param role  当前用户角色
     * @return 视图
     */
    public Map<String, Object> view(KbSpaceEntity space, KbRole role) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("kbId", space.getKbId());
        map.put("name", space.getName());
        map.put("description", space.getDescription());
        map.put("ownerId", space.getOwnerId());
        map.put("status", space.effectiveStatus());
        map.put("createdAt", space.getCreatedAt() == null ? null : space.getCreatedAt().toString());
        map.put("updatedAt", space.getUpdatedAt() == null ? null : space.getUpdatedAt().toString());
        map.put("deletedAt", space.getDeletedAt() == null ? null : space.getDeletedAt().toString());
        map.put("role", role == null ? null : role.name());
        map.put("memberCount", memberRepository.countByKbId(space.getKbId()));
        map.put("quota", quotaService.view(space.getKbId()));
        map.put("moduleEnabled", properties.isEnabled());
        map.put("rbacEnabled", properties.isRbacEnabled());
        return map;
    }
}
