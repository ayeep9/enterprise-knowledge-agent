package com.rag.gateway.kb;

import com.rag.common.ApiResponse;
import com.rag.common.context.UserContext;
import com.rag.kb.config.KbSpaceProperties;
import com.rag.kb.entity.KbSpaceMemberEntity;
import com.rag.kb.space.KbQuotaService;
import com.rag.kb.space.KbSpaceService;
import com.rag.kb.space.rbac.KbRbacService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 知识库空间 / 成员 RBAC / 配额 API KbSpaceMemberController（P19，gateway 层）
 * ----------------------------------------------------------------------------
 * POST   /api/kb/spaces                          创建空间
 * GET    /api/kb/spaces                          我可见的空间列表
 * GET    /api/kb/spaces/{kbId}                   空间详情
 * PUT    /api/kb/spaces/{kbId}                   编辑空间
 * POST   /api/kb/spaces/{kbId}/disable|enable    停用 / 启用
 * DELETE /api/kb/spaces/{kbId}                   软删除（OWNER，需无未删除文档）
 * GET    /api/kb/spaces/{kbId}/members           成员列表
 * POST   /api/kb/spaces/{kbId}/members           新增成员 {userId, role}
 * PUT    /api/kb/spaces/{kbId}/members/{userId}  变更角色 {role}
 * DELETE /api/kb/spaces/{kbId}/members/{userId}  移除成员
 * GET    /api/kb/spaces/{kbId}/quota             配额 + 用量
 * PUT    /api/kb/spaces/{kbId}/quota             修改配额
 * GET    /api/kb/spaces/status                   运行态快照
 *
 * 身份取认证上下文（UserContext）；RBAC 由 @RequireKbRole / KbRbacService 统一判定，
 * 越权返回 403（code=1003）。ai.kb.space.enabled=false（Nacos 热刷新）时全部 503。
 * ============================================================================
 */
@RestController
@RequestMapping("/api/kb/spaces")
public class KbSpaceMemberController {

    private final KbSpaceService spaceService;

    private final KbRbacService rbac;

    private final KbQuotaService quotaService;

    private final KbSpaceProperties properties;

    /**
     * Spring 构造注入。
     *
     * @param spaceService 空间服务
     * @param rbac         RBAC 服务
     * @param quotaService 配额服务
     * @param properties   空间配置
     */
    public KbSpaceMemberController(KbSpaceService spaceService, KbRbacService rbac,
                                   KbQuotaService quotaService, KbSpaceProperties properties) {
        this.spaceService = spaceService;
        this.rbac = rbac;
        this.quotaService = quotaService;
        this.properties = properties;
    }

    /**
     * 创建空间。
     *
     * @param body {name, description}
     * @return 空间视图
     */
    @PostMapping
    public ResponseEntity<ApiResponse<Map<String, Object>>> create(@RequestBody(required = false) Map<String, Object> body) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        Map<String, Object> payload = body == null ? Map.of() : body;
        String name = str(payload.get("name"));
        String description = str(payload.get("description"));
        return ResponseEntity.ok(ApiResponse.ok(spaceService.create(name, description, user(), null)));
    }

    /**
     * 我可见的空间列表。
     *
     * @return 列表
     */
    @GetMapping
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> list() {
        if (!properties.isEnabled()) {
            return disabled();
        }
        return ResponseEntity.ok(ApiResponse.ok(spaceService.list(user())));
    }

    /**
     * 空间详情。
     *
     * @param kbId 空间 ID
     * @return 视图
     */
    @GetMapping("/{kbId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> get(@PathVariable("kbId") String kbId) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        return ResponseEntity.ok(ApiResponse.ok(spaceService.get(kbId, user(), null)));
    }

    /**
     * 编辑空间。
     *
     * @param kbId 空间 ID
     * @param body {name, description}
     * @return 视图
     */
    @PutMapping("/{kbId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> update(@PathVariable("kbId") String kbId,
                                                                   @RequestBody(required = false) Map<String, Object> body) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        Map<String, Object> payload = body == null ? Map.of() : body;
        return ResponseEntity.ok(ApiResponse.ok(
                spaceService.update(kbId, str(payload.get("name")), str(payload.get("description")), user(), null)));
    }

    /**
     * 停用空间。
     *
     * @param kbId 空间 ID
     * @return 视图
     */
    @PostMapping("/{kbId}/disable")
    public ResponseEntity<ApiResponse<Map<String, Object>>> disable(@PathVariable("kbId") String kbId) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        return ResponseEntity.ok(ApiResponse.ok(spaceService.disable(kbId, user(), null)));
    }

    /**
     * 启用空间。
     *
     * @param kbId 空间 ID
     * @return 视图
     */
    @PostMapping("/{kbId}/enable")
    public ResponseEntity<ApiResponse<Map<String, Object>>> enable(@PathVariable("kbId") String kbId) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        return ResponseEntity.ok(ApiResponse.ok(spaceService.enable(kbId, user(), null)));
    }

    /**
     * 软删除空间。
     *
     * @param kbId 空间 ID
     * @return 视图
     */
    @DeleteMapping("/{kbId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> delete(@PathVariable("kbId") String kbId) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        return ResponseEntity.ok(ApiResponse.ok(spaceService.delete(kbId, user(), null)));
    }

    /**
     * 成员列表（READER 及以上）。
     *
     * @param kbId 空间 ID
     * @return 成员列表
     */
    @GetMapping("/{kbId}/members")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> members(@PathVariable("kbId") String kbId) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        String userId = user();
        rbac.require(kbId, userId, com.rag.kb.space.rbac.KbRole.READER, false, "查看成员", null);
        List<Map<String, Object>> list = new ArrayList<>();
        for (KbSpaceMemberEntity member : rbac.members(kbId)) {
            list.add(memberView(member));
        }
        return ResponseEntity.ok(ApiResponse.ok(list));
    }

    /**
     * 新增成员（ADMIN 及以上；授予 ADMIN 仅 OWNER）。
     *
     * @param kbId 空间 ID
     * @param body {userId, role}
     * @return 成员视图
     */
    @PostMapping("/{kbId}/members")
    public ResponseEntity<ApiResponse<Map<String, Object>>> addMember(@PathVariable("kbId") String kbId,
                                                                     @RequestBody Map<String, Object> body) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        Map<String, Object> payload = body == null ? Map.of() : body;
        KbSpaceMemberEntity member = rbac.addMember(kbId, str(payload.get("userId")),
                str(payload.get("role")), user(), null);
        return ResponseEntity.ok(ApiResponse.ok(memberView(member)));
    }

    /**
     * 变更成员角色。
     *
     * @param kbId   空间 ID
     * @param userId 目标用户
     * @param body   {role}
     * @return 成员视图
     */
    @PutMapping("/{kbId}/members/{userId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> changeRole(@PathVariable("kbId") String kbId,
                                                                      @PathVariable("userId") String userId,
                                                                      @RequestBody Map<String, Object> body) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        Map<String, Object> payload = body == null ? Map.of() : body;
        KbSpaceMemberEntity member = rbac.changeRole(kbId, userId, str(payload.get("role")), user(), null);
        return ResponseEntity.ok(ApiResponse.ok(memberView(member)));
    }

    /**
     * 移除成员。
     *
     * @param kbId   空间 ID
     * @param userId 目标用户
     * @return 结果 {removed:true}
     */
    @DeleteMapping("/{kbId}/members/{userId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> removeMember(@PathVariable("kbId") String kbId,
                                                                        @PathVariable("userId") String userId) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        rbac.removeMember(kbId, userId, user(), null);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("kbId", kbId);
        result.put("userId", userId);
        result.put("removed", true);
        return ResponseEntity.ok(ApiResponse.ok(result));
    }

    /**
     * 配额 + 用量。
     *
     * @param kbId 空间 ID
     * @return 视图
     */
    @GetMapping("/{kbId}/quota")
    public ResponseEntity<ApiResponse<Map<String, Object>>> quota(@PathVariable("kbId") String kbId) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        String userId = user();
        rbac.require(kbId, userId, com.rag.kb.space.rbac.KbRole.READER, false, "查看配额", null);
        return ResponseEntity.ok(ApiResponse.ok(quotaService.view(kbId)));
    }

    /**
     * 修改配额（ADMIN 及以上）。
     *
     * @param kbId 空间 ID
     * @param body {maxDocuments, maxChunks, maxStorageBytes}（0=不限，缺省=不变）
     * @return 视图
     */
    @PutMapping("/{kbId}/quota")
    public ResponseEntity<ApiResponse<Map<String, Object>>> updateQuota(@PathVariable("kbId") String kbId,
                                                                       @RequestBody(required = false) Map<String, Object> body) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        String userId = user();
        rbac.require(kbId, userId, com.rag.kb.space.rbac.KbRole.ADMIN, true, "修改配额", null);
        Map<String, Object> payload = body == null ? Map.of() : body;
        quotaService.update(kbId, integer(payload.get("maxDocuments")), integer(payload.get("maxChunks")),
                longValue(payload.get("maxStorageBytes")), userId, null);
        return ResponseEntity.ok(ApiResponse.ok(quotaService.view(kbId)));
    }

    /**
     * 空间模块运行态快照。
     *
     * @param kbId 可选空间 ID（给出时附该空间配额视图）
     * @return 快照
     */
    @GetMapping("/status")
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(
            @RequestParam(value = "kbId", required = false) String kbId) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("enabled", properties.isEnabled());
        map.put("rbacEnabled", properties.isRbacEnabled());
        map.put("quotaEnabled", properties.isQuotaEnabled());
        map.put("auditEnabled", properties.isAuditEnabled());
        map.put("allowQueueWhenExceeded", properties.isAllowQueueWhenExceeded());
        map.put("readAllowedWhenDisabled", properties.isReadAllowedWhenDisabled());
        map.put("allowPlatformAdmin", properties.isAllowPlatformAdmin());
        map.put("disabledSpaces", properties.getDisabledSpaces());
        map.put("defaultMaxDocuments", properties.effectiveDefaultMaxDocuments());
        map.put("defaultMaxChunks", properties.effectiveDefaultMaxChunks());
        map.put("defaultMaxStorageBytes", properties.effectiveDefaultMaxStorageBytes());
        if (kbId != null && !kbId.isBlank()) {
            map.put("quota", quotaService.view(kbId));
        }
        return ResponseEntity.ok(ApiResponse.ok(map));
    }

    /** 当前用户。 */
    private String user() {
        return UserContext.currentUserId();
    }

    private Map<String, Object> memberView(KbSpaceMemberEntity member) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("kbId", member.getKbId());
        map.put("userId", member.getUserId());
        map.put("role", member.getRole());
        map.put("grantedBy", member.getGrantedBy());
        map.put("createdAt", member.getCreatedAt() == null ? null : member.getCreatedAt().toString());
        map.put("updatedAt", member.getUpdatedAt() == null ? null : member.getUpdatedAt().toString());
        return map;
    }

    private String str(Object value) {
        return value == null ? null : value.toString();
    }

    private Integer integer(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(value.toString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Long longValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(value.toString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 开关关闭时的统一 503 响应。 */
    private <T> ResponseEntity<ApiResponse<T>> disabled() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(ApiResponse.fail(9999, "空间模块已关闭（ai.kb.space.enabled=false）"));
    }
}
