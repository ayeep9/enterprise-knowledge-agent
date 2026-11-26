package com.rag.gateway.tenant;

import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.rag.common.ApiResponse;
import com.rag.common.context.UserContext;

import lombok.RequiredArgsConstructor;

/**
 * 租户管理接口（P30）：仅平台超级管理员可调用（租户管理员走 /overview 本租户视图）。
 */
@RestController
@RequestMapping("/api/tenant")
@RequiredArgsConstructor
public class TenantController {

    private final TenantAdminService tenantAdminService;

    /**
     * 租户列表 + 各租户配额使用。
     *
     * @return 列表
     */
    @GetMapping("/list")
    public ApiResponse<List<Map<String, Object>>> list() {
        tenantAdminService.requirePlatformAdmin(UserContext.currentUserId());
        return ApiResponse.ok(tenantAdminService.list());
    }

    /**
     * 新增/更新租户。
     *
     * @param body 租户字段
     * @return 保存结果
     */
    @Sensitive
    @PostMapping("/save")
    public ApiResponse<Map<String, Object>> save(@RequestBody Map<String, Object> body) {
        tenantAdminService.requirePlatformAdmin(UserContext.currentUserId());
        return ApiResponse.ok(tenantAdminService.save(body));
    }

    /**
     * 配额配置。
     *
     * @param body tenantId + limits
     * @return 更新结果
     */
    @PostMapping("/quota")
    public ApiResponse<Map<String, Object>> quota(@RequestBody Map<String, Object> body) {
        tenantAdminService.requirePlatformAdmin(UserContext.currentUserId());
        return ApiResponse.ok(tenantAdminService.quota(body));
    }

    /**
     * 租户大盘：平台超管看全部或指定租户，租户管理员仅本租户。
     *
     * @param tenantId 指定租户（可空）
     * @return 大盘
     */
    @GetMapping("/overview")
    public ApiResponse<Map<String, Object>> overview(
            @RequestParam(required = false) String tenantId) {
        return ApiResponse.ok(tenantAdminService.overview(UserContext.currentUserId(), tenantId));
    }
}