package com.rag.gateway.slo;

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

import lombok.Data;
import lombok.RequiredArgsConstructor;

/**
 * ============================================================================
 * SLO 运维接口 SloController（P31 交付物 5）
 * ----------------------------------------------------------------------------
 * GET  /api/slo/overview             SLO 大盘（租户/空间达标率、慢占比、热点数、池水位）
 * GET  /api/slo/slow-query/list      慢查询采样检索（tenantId/traceId/engineMode/limit）
 * POST /api/slo/slow-query/replay    按采样 ID 回放（仅平台 ADMIN，高危 1016 拒绝）
 * GET  /api/slo/hotkey/list          实时热点清单
 * GET  /api/slo/rules                当前生效阈值（默认/租户/空间/引擎/模型）
 * GET  /api/slo/pool                 快慢线程池水位
 * 权限全部下沉到 SloAdminService/TenantAdminService，返回 1009/1012–1016 由全局异常处理。
 * ============================================================================
 */
@RestController
@RequestMapping("/api/slo")
@RequiredArgsConstructor
public class SloController {

    private final SloAdminService adminService;

    private final SloThreadPoolManager poolManager;

    @GetMapping("/overview")
    public ApiResponse<Map<String, Object>> overview(@RequestParam(required = false) String tenantId) {
        return ApiResponse.ok(adminService.overview(UserContext.currentUserId(), tenantId));
    }

    @GetMapping("/slow-query/list")
    public ApiResponse<Map<String, Object>> slowQueries(@RequestParam(required = false) String tenantId,
                                                        @RequestParam(required = false) String traceId,
                                                        @RequestParam(required = false) String engineMode,
                                                        @RequestParam(defaultValue = "50") int limit) {
        return ApiResponse.ok(adminService.slowQueries(UserContext.currentUserId(), tenantId, traceId, engineMode,
                limit));
    }

    @PostMapping("/slow-query/replay")
    public ApiResponse<Map<String, Object>> replay(@RequestBody ReplayRequest request) {
        return ApiResponse.ok(adminService.replay(UserContext.currentUserId(), request.getId()));
    }

    @GetMapping("/hotkey/list")
    public ApiResponse<List<Map<String, Object>>> hotkeys(@RequestParam(required = false) String tenantId) {
        return ApiResponse.ok(adminService.hotkeys(UserContext.currentUserId(), tenantId));
    }

    @GetMapping("/rules")
    public ApiResponse<Map<String, Object>> rules() {
        return ApiResponse.ok(adminService.rules());
    }

    @GetMapping("/pool")
    public ApiResponse<Map<String, Object>> pool() {
        return ApiResponse.ok(poolManager.view());
    }

    /** 回放请求体。 */
    @Data
    public static class ReplayRequest {
        /** 采样 ID */
        private Long id;
    }
}
