package com.rag.gateway.kb;

import com.rag.common.ApiResponse;
import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.context.UserContext;
import com.rag.kb.mining.DatasetExporter;
import com.rag.kb.mining.MiningProperties;
import com.rag.kb.mining.MiningService;
import com.rag.kb.pipeline.KbAccessDeniedException;
import com.rag.kb.space.rbac.KbRbacService;
import com.rag.kb.space.rbac.KbRole;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 难例挖掘管理接口 KbMiningController（P29 交付物 7）
 * ----------------------------------------------------------------------------
 *   GET  /api/kb/mining/report                 难例分布报表（READER 可读）
 *   POST /api/kb/mining/run                    立即挖掘（空间 ADMIN+）
 *   GET  /api/kb/mining/export                 SFT JSONL / CSV（空间 ADMIN+；平台 ADMIN 可 __all__）
 *   POST /api/kb/mining/reindex/trigger        手动触发重索引（空间 ADMIN+）
 *   GET  /api/kb/mining/reindex/tasks          任务列表（READER 可读）
 *   POST /api/kb/mining/reindex/{taskId}/cancel 撤销（空间 ADMIN+，终态留痕）
 * 权限失败统一 HTTP 200 + code=1003（与 P23/P25 管理接口一致）。
 * ============================================================================
 */
@Slf4j
@RestController
@RequestMapping("/api/kb/mining")
public class KbMiningController {

    /** 平台管理员全空间导出标识。 */
    private static final String ALL = "__all__";

    private final MiningService miningService;

    private final MiningProperties properties;

    private final KbRbacService rbac;

    public KbMiningController(MiningService miningService, MiningProperties properties, KbRbacService rbac) {
        this.miningService = miningService;
        this.properties = properties;
        this.rbac = rbac;
    }

    /** 权限失败：HTTP 200 + code=1003（前端按 code 处理）。 */
    @ExceptionHandler(KbAccessDeniedException.class)
    public ResponseEntity<ApiResponse<Map<String, Object>>> denied(KbAccessDeniedException e) {
        return ResponseEntity.ok(ApiResponse.fail(ErrorCode.FORBIDDEN.getCode(), e.getMessage()));
    }

    /** 参数/业务失败（P30：租户配额超限保留 1010 业务码并返回 429）。 */
    @ExceptionHandler({BizException.class, IllegalArgumentException.class})
    public ResponseEntity<ApiResponse<Map<String, Object>>> badRequest(RuntimeException e) {
        if (e instanceof BizException biz) {
            if (biz.getErrorCode() == ErrorCode.TENANT_QUOTA_EXCEEDED) {
                return ResponseEntity.status(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS)
                        .body(ApiResponse.fail(biz.getErrorCode().getCode(), e.getMessage()));
            }
            return ResponseEntity.ok(ApiResponse.fail(biz.getErrorCode().getCode(), e.getMessage()));
        }
        return ResponseEntity.ok(ApiResponse.fail(ErrorCode.BAD_REQUEST.getCode(), e.getMessage()));
    }

    /** 难例分布报表。 */
    @GetMapping("/report")
    public ApiResponse<Map<String, Object>> report(@RequestParam(required = false) String kbId) {
        String userId = UserContext.currentUserId();
        String space = rbac.resolveKbId(kbId, userId);
        rbac.require(space, userId, KbRole.READER, false, "mining-report", null);
        return ApiResponse.ok(miningService.report(space));
    }

    /** 立即执行挖掘（手工补偿，不影响自动调度）。 */
    @PostMapping("/run")
    public ApiResponse<Map<String, Object>> run(@RequestBody(required = false) Map<String, Object> body) {
        String userId = UserContext.currentUserId();
        String space = rbac.resolveKbId(str(body, "kbId"), userId);
        rbac.require(space, userId, KbRole.ADMIN, true, "mining-run", null);
        if (!properties.isEnabled()) {
            return ApiResponse.fail(ErrorCode.INTERNAL_ERROR.getCode(), "挖掘已关闭（rag.mining.enabled=false）");
        }
        return ApiResponse.ok(miningService.submitMining(space, userId));
    }

    /** 数据集导出：jsonl（SFT）或 csv（清单）。 */
    @GetMapping("/export")
    public ResponseEntity<byte[]> export(@RequestParam(required = false) String kbId,
                                         @RequestParam(defaultValue = "jsonl") String format) {
        String userId = UserContext.currentUserId();
        boolean all = kbId != null && ALL.equalsIgnoreCase(kbId);
        String space;
        if (all) {
            if (!rbac.isPlatformAdmin(userId)) {
                throw new KbAccessDeniedException("全空间导出需要平台管理员权限");
            }
            space = ALL;
        } else {
            space = rbac.resolveKbId(kbId, userId);
            rbac.require(space, userId, KbRole.ADMIN, true, "mining-export", null);
        }
        String fmt = "csv".equalsIgnoreCase(format) ? "csv" : "jsonl";
        // P30：导出频次配额（按租户日计数，超限 1010/429 并联动 P25 工单）。
        com.rag.gateway.tenant.TenantQuotaService quota = com.rag.gateway.tenant.TenantQuotaService.get();
        if (quota != null) {
            quota.consumeExport(com.rag.common.tenant.TenantContext.currentTenant());
        }
        DatasetExporter.ExportResult result = miningService.export(space, fmt, userId);
        byte[] bytes = result.content().getBytes(StandardCharsets.UTF_8);
        if ("csv".equals(fmt)) {
            byte[] withBom = new byte[bytes.length + 3];
            withBom[0] = (byte) 0xEF;
            withBom[1] = (byte) 0xBB;
            withBom[2] = (byte) 0xBF;
            System.arraycopy(bytes, 0, withBom, 3, bytes.length);
            bytes = withBom;
        }
        String filename = "mining-" + space.replaceAll("[^a-zA-Z0-9_-]", "_") + "-" + result.batchId()
                + ("csv".equals(fmt) ? ".csv" : ".jsonl");
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType("csv".equals(fmt)
                ? new MediaType("text", "csv", StandardCharsets.UTF_8)
                : new MediaType("application", "x-ndjson", StandardCharsets.UTF_8));
        headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"");
        headers.set("X-Export-Batch", result.batchId());
        headers.set("X-Export-Rows", String.valueOf(result.rows()));
        headers.set("X-Export-Sha256", result.sha256());
        return new ResponseEntity<>(bytes, headers, org.springframework.http.HttpStatus.OK);
    }

    /** 手动触发重索引（幂等 + 冷却）。 */
    @PostMapping("/reindex/trigger")
    public ApiResponse<Map<String, Object>> trigger(@RequestBody(required = false) Map<String, Object> body) {
        String userId = UserContext.currentUserId();
        String space = rbac.resolveKbId(str(body, "kbId"), userId);
        rbac.require(space, userId, KbRole.ADMIN, true, "mining-reindex-trigger", null);
        return ApiResponse.ok(miningService.triggerReindex(space, userId));
    }

    /** 重索引任务列表。 */
    @GetMapping("/reindex/tasks")
    public ApiResponse<Map<String, Object>> tasks(@RequestParam(required = false) String kbId,
                                                  @RequestParam(defaultValue = "20") int limit) {
        String userId = UserContext.currentUserId();
        String space = rbac.resolveKbId(kbId, userId);
        rbac.require(space, userId, KbRole.READER, false, "mining-reindex-tasks", null);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kbId", space);
        data.put("items", miningService.reindexTasks(space, limit));
        return ApiResponse.ok(data);
    }

    /** 撤销重索引任务（RUNNING 亦可，后台逐篇检查后停止）。 */
    @PostMapping("/reindex/{taskId}/cancel")
    public ApiResponse<Map<String, Object>> cancel(@org.springframework.web.bind.annotation.PathVariable Long taskId,
                                                   @RequestBody(required = false) Map<String, Object> body) {
        String userId = UserContext.currentUserId();
        String space = rbac.resolveKbId(str(body, "kbId"), userId);
        rbac.require(space, userId, KbRole.ADMIN, true, "mining-reindex-cancel", null);
        return ApiResponse.ok(miningService.cancelReindex(taskId, space, userId, str(body, "reason")));
    }

    /** 开关与阈值快照（READER 可读，便于运维确认 Nacos 是否生效）。 */
    @GetMapping("/status")
    public ApiResponse<Map<String, Object>> status(@RequestParam(required = false) String kbId) {
        String userId = UserContext.currentUserId();
        String space = rbac.resolveKbId(kbId, userId);
        rbac.require(space, userId, KbRole.READER, false, "mining-status", null);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("enabled", properties.isEnabled());
        data.put("autoMineEnabled", properties.isAutoMineEnabled());
        data.put("autoMineIntervalMinutes", properties.effectiveAutoMineIntervalMinutes());
        data.put("reindexEnabled", properties.isReindexEnabled());
        data.put("exportEnabled", properties.isExportEnabled());
        data.put("windowHours", properties.effectiveWindowHours());
        data.put("lowScoreThreshold", properties.effectiveLowScoreThreshold());
        data.put("reindexBadRateThreshold", properties.effectiveReindexBadRateThreshold());
        data.put("reindexCooldownHours", properties.effectiveReindexCooldownHours());
        return ApiResponse.ok(data);
    }

    private static String str(Map<String, Object> body, String key) {
        if (body == null) {
            return null;
        }
        Object value = body.get(key);
        return value == null ? null : String.valueOf(value);
    }
}
