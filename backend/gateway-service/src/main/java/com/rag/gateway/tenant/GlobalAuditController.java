package com.rag.gateway.tenant;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.rag.common.ApiResponse;
import com.rag.common.context.UserContext;
import com.rag.common.tenant.SensitiveMasker;

import lombok.RequiredArgsConstructor;

/**
 * 全局审计总览（P30）：平台超管全租户，租户管理员仅本租户；支持时间范围与 CSV 导出。
 */
@RestController
@RequestMapping("/api/audit")
@RequiredArgsConstructor
public class GlobalAuditController {

    private final TenantAdminService tenantAdminService;

    /**
     * 审计事件列表。
     *
     * @param tenantId 租户（可空）
     * @param from 起始时间
     * @param to 结束时间
     * @param limit 上限
     * @return 事件
     */
    @Sensitive
    @GetMapping("/global")
    public ApiResponse<List<Map<String, Object>>> global(
            @RequestParam(required = false) String tenantId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime to,
            @RequestParam(defaultValue = "200") int limit) {
        String scope = tenantAdminService.resolveAuditScope(UserContext.currentUserId(), tenantId);
        return ApiResponse.ok(tenantAdminService.audit(scope, from, to, limit));
    }

    /**
     * 审计 CSV 导出（逐字段脱敏，响应头带 SHA-256）。
     *
     * @param tenantId 租户（可空）
     * @param from 起始时间
     * @param to 结束时间
     * @return CSV 文件
     */
    @GetMapping("/export")
    public ResponseEntity<byte[]> export(
            @RequestParam(required = false) String tenantId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime to) throws Exception {
        String scope = tenantAdminService.resolveAuditScope(UserContext.currentUserId(), tenantId);
        TenantQuotaService quota = TenantQuotaService.get();
        if (quota != null) {
            quota.consumeExport(com.rag.common.tenant.TenantContext.currentTenant());
        }
        List<Map<String, Object>> rows = tenantAdminService.auditForExport(scope, from, to);
        StringBuilder csv = new StringBuilder("event_type,tenant_id,actor,target,trace_id,event_time,detail\n");
        for (Map<String, Object> row : rows) {
            Map<String, Object> masked = new LinkedHashMap<>();
            row.forEach((k, v) -> masked.put(k, SensitiveMasker.maskObject(v)));
            List<String> cells = new ArrayList<>();
            for (String key : List.of("event_type", "tenant_id", "actor", "target", "trace_id", "event_time", "detail")) {
                cells.add(csvCell(masked.get(key)));
            }
            csv.append(String.join(",", cells)).append('\n');
        }
        byte[] body = csv.toString().getBytes(StandardCharsets.UTF_8);
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        String filename = "tenant-audit-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss")) + ".csv";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=" + filename)
                .header("X-Content-Sha256", sha)
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(body);
    }

    private String csvCell(Object value) {
        if (value == null) {
            return "";
        }
        String s = String.valueOf(value);
        if (s.contains(",") || s.contains("\"") || s.contains("\n")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }
}