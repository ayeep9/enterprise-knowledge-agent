package com.rag.gateway.kb;

import com.rag.common.ApiResponse;
import com.rag.common.ErrorCode;
import com.rag.common.context.UserContext;
import com.rag.kb.diagnose.config.DiagnoseProperties;
import com.rag.kb.diagnose.AlarmTicketService;
import com.rag.kb.diagnose.DiagnosisEngine;
import com.rag.kb.pipeline.KbAccessDeniedException;
import com.rag.kb.space.rbac.KbRbacService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;

/**
 * ============================================================================
 * 检索异常诊断 + 告警工单管理 API KbDiagnoseController（P25，gateway 层）
 * ----------------------------------------------------------------------------
 * GET  /api/kb/diagnose/status                 运行态（开关/窗口/工单计数/指标/规则开关）
 * GET  /api/kb/diagnose/tickets                工单列表（空间 READER 可读；不传空间=平台管理员全量）
 * GET  /api/kb/diagnose/tickets/{ticketId}     工单详情（含指标快照/样本快照/联动链接）
 * POST /api/kb/diagnose/tickets/{id}/resolve   标记已处理（空间 ADMIN/OWNER 或平台管理员）
 * POST /api/kb/diagnose/tickets/{id}/silence   临时静默（同上）
 * POST /api/kb/diagnose/tickets/{id}/suppress  单条抑制（同上）
 * GET  /api/kb/diagnose/tickets/export         CSV 快照导出（空间 ADMIN/OWNER 或平台管理员）
 * POST /api/kb/diagnose/run                    手动触发一轮诊断（仅平台管理员）
 * GET  /api/kb/diagnose/root-causes            根因枚举字典
 *
 * 权限：全部动作在 Service 内复用 P19/P20 RBAC（失败 → HTTP 200 + code=1003）。
 * 开关：rag.diagnose.enabled=false 时调度停止、手动诊断 503(2023)，读接口仍可用（存量工单可处理）。
 * ============================================================================
 */
@RestController
@RequestMapping("/api/kb/diagnose")
public class KbDiagnoseController {

    private static final DateTimeFormatter FILE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final AlarmTicketService ticketService;

    private final DiagnosisEngine engine;

    private final DiagnoseProperties properties;

    private final KbRbacService rbac;

    public KbDiagnoseController(AlarmTicketService ticketService, DiagnosisEngine engine,
                                DiagnoseProperties properties, KbRbacService rbac) {
        this.ticketService = ticketService;
        this.engine = engine;
        this.properties = properties;
        this.rbac = rbac;
    }

    /**
     * 控制器内越权统一翻成 HTTP 200 + 业务码 1003（与 P23 评估端点一致）。
     *
     * @param e 越权异常
     * @return HTTP 200 + code=1003
     */
    @ExceptionHandler(KbAccessDeniedException.class)
    public ResponseEntity<ApiResponse<Void>> handleAccessDenied(KbAccessDeniedException e) {
        return ResponseEntity.ok(ApiResponse.fail(ErrorCode.FORBIDDEN.getCode(), e.getMessage()));
    }

    /** 运行态快照。 */
    @GetMapping("/status")
    public ApiResponse<Map<String, Object>> status() {
        return ApiResponse.ok(ticketService.status(UserContext.currentUserId()));
    }

    /** 工单列表。 */
    @GetMapping("/tickets")
    public ApiResponse<Map<String, Object>> tickets(
            @RequestParam(required = false) String spaceId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String rootCause,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(ticketService.list(UserContext.currentUserId(), spaceId, status, rootCause,
                page, size));
    }

    /** 工单详情。 */
    @GetMapping("/tickets/{ticketId}")
    public ApiResponse<Map<String, Object>> detail(@PathVariable long ticketId) {
        return ApiResponse.ok(ticketService.detail(UserContext.currentUserId(), ticketId));
    }

    /** 标记已处理。 */
    @PostMapping("/tickets/{ticketId}/resolve")
    public ApiResponse<Map<String, Object>> resolve(@PathVariable long ticketId,
                                                    @RequestBody(required = false) Map<String, Object> body) {
        String note = body == null ? null : str(body.get("note"));
        return ApiResponse.ok(ticketService.resolve(UserContext.currentUserId(), ticketId, note));
    }

    /** 临时静默。 */
    @PostMapping("/tickets/{ticketId}/silence")
    public ApiResponse<Map<String, Object>> silence(@PathVariable long ticketId,
                                                    @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.ok(ticketService.silence(UserContext.currentUserId(), ticketId,
                intOf(body == null ? null : body.get("minutes"))));
    }

    /** 单条抑制。 */
    @PostMapping("/tickets/{ticketId}/suppress")
    public ApiResponse<Map<String, Object>> suppress(@PathVariable long ticketId,
                                                     @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.ok(ticketService.suppress(UserContext.currentUserId(), ticketId,
                intOf(body == null ? null : body.get("hours"))));
    }

    /** CSV 快照导出。 */
    @GetMapping("/tickets/export")
    public ResponseEntity<byte[]> export(@RequestParam(required = false) String spaceId,
                                         @RequestParam(required = false) String status) {
        byte[] bytes = ticketService.export(UserContext.currentUserId(), spaceId, status);
        String fileName = "alarm-tickets-" + LocalDateTime.now().format(FILE_FMT) + ".csv";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + fileName + "\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(bytes);
    }

    /** 手动触发一轮诊断（仅平台管理员）。 */
    @PostMapping("/run")
    public ResponseEntity<ApiResponse<Map<String, Object>>> run(
            @RequestParam(required = false) String kbId) {
        String userId = UserContext.currentUserId();
        if (!rbac.isPlatformAdmin(userId)) {
            return ResponseEntity.ok(ApiResponse.fail(ErrorCode.FORBIDDEN.getCode(),
                    "手动触发诊断需要平台管理员权限"));
        }
        if (!properties.isEnabled()) {
            return ResponseEntity.status(503).body(ApiResponse.fail(
                    ErrorCode.DIAGNOSE_DISABLED.getCode(), "诊断总开关已关闭（rag.diagnose.enabled=false）"));
        }
        return ResponseEntity.ok(ApiResponse.ok(engine.runOnce(kbId)));
    }

    /** 根因枚举字典。 */
    @GetMapping("/root-causes")
    public ApiResponse<Map<String, Object>> rootCauses() {
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("rootCauses", ticketService.rootCauses());
        return ApiResponse.ok(data);
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static Integer intOf(Object v) {
        if (v == null || String.valueOf(v).isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
