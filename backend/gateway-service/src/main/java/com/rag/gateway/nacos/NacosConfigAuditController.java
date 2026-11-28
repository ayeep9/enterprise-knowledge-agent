package com.rag.gateway.nacos;

import com.rag.common.ApiResponse;
import com.rag.common.context.UserContext;
import com.rag.gateway.tenant.TenantAdminService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * P30 Nacos 配置变更查询接口
 * ----------------------------------------------------------------------------
 * GET /api/ops/config-audit?dataId=rag-gateway.yaml&limit=20
 * 平台管理员可查；返回每次变更的变更键与新老配置全文（供排障对比）。
 * ============================================================================
 */
@RestController
@RequestMapping("/api/ops/config-audit")
@RequiredArgsConstructor
public class NacosConfigAuditController {

    private final NacosConfigAuditService auditService;
    private final TenantAdminService tenantAdminService;
    private final NacosAuditProperties properties;

    /**
     * 查询配置变更历史。
     *
     * @param dataId dataId（缺省取当前监听的配置）
     * @param limit  条数
     * @return 变更记录
     */
    @GetMapping
    public ApiResponse<List<Map<String, Object>>> list(
            @RequestParam(value = "dataId", required = false) String dataId,
            @RequestParam(value = "limit", defaultValue = "20") int limit) {
        tenantAdminService.requirePlatformAdmin(UserContext.currentUserId());
        String target = dataId == null || dataId.isBlank() ? properties.getDataId() : dataId;
        return ApiResponse.ok(auditService.list(target, limit));
    }
}
