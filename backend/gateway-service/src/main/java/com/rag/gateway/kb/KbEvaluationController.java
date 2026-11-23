package com.rag.gateway.kb;

import com.rag.common.ApiResponse;
import com.rag.common.ErrorCode;
import com.rag.common.context.UserContext;
import com.rag.kb.config.EvaluationProperties;
import com.rag.kb.pipeline.KbAccessDeniedException;
import com.rag.kb.evaluation.sample.RetrievalSampleSampler;
import com.rag.kb.evaluation.sample.SampleQueueDispatcher;
import com.rag.kb.evaluation.service.RetrievalEvaluationService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 检索质量评估管理 API KbEvaluationController（P23，gateway 层）
 * ----------------------------------------------------------------------------
 * POST /api/kb/evaluation/task/create        创建评估任务（平台 ADMIN；回填该空间未绑定样本）
 * GET  /api/kb/evaluation/task/list          任务列表（平台 ADMIN 全量；空间 ADMIN 仅本空间）
 * POST /api/kb/evaluation/task/stop          停用任务（不再派新单，存量可读）
 * GET  /api/kb/evaluation/task/samples       样本分页（taskId/version/page/size；空间 READER 可读）
 * POST /api/kb/evaluation/ticket/assign      分配标注工单（空间 OWNER/ADMIN；受派人需 EDITOR+）
 * POST /api/kb/evaluation/ticket/submit      提交三维打分（1–5 + 备注 + 坏样本标记）
 * GET  /api/kb/evaluation/ticket/mine        我的待标注工单
 * GET  /api/kb/evaluation/report             A/B 分组报表（taskId 或 kbId + expId）
 * GET  /api/kb/evaluation/export?taskId=     CSV 快照导出（平台 ADMIN；含签名/召回/融合正文）
 * GET  /api/kb/evaluation/status             运行态（开关/比例/队列深度/计数）
 *
 * 权限：全部动作在 Service 内复用 P19 RBAC（失败 → 1003），READER 越权打分为 1003。
 * 开关：enabled=false 时采样旁路、写接口 503、读接口仍可用（便于灰度观测与存量标注）。
 * ============================================================================
 */
@RestController
@RequestMapping("/api/kb/evaluation")
public class KbEvaluationController {

    private final RetrievalEvaluationService evaluationService;

    private final EvaluationProperties properties;

    private final RetrievalSampleSampler sampler;

    private final SampleQueueDispatcher dispatcher;

    public KbEvaluationController(RetrievalEvaluationService evaluationService,
                                  EvaluationProperties properties,
                                  RetrievalSampleSampler sampler,
                                  SampleQueueDispatcher dispatcher) {
        this.evaluationService = evaluationService;
        this.properties = properties;
        this.sampler = sampler;
        this.dispatcher = dispatcher;
    }

    /**
     * 本控制器内的越权异常统一翻成 HTTP 200 + 业务码 1003。
     * <p>
     * 背景：{@code KbAccessDeniedException} 被 {@code KbImportExceptionHandler}
     * （全局 advice，仅处理该异常）提前接管并返回 HTTP 403；但 P23 门禁⑤要求
     * READER 访问 submit/assign 返回业务码 1003，故在控制器内本地接管，
     * 只影响评估端点，其余 kb 接口行为不变。
     * </p>
     *
     * @param e 越权异常
     * @return HTTP 200 + code=1003
     */
    @ExceptionHandler(KbAccessDeniedException.class)
    public ResponseEntity<ApiResponse<Void>> handleAccessDenied(KbAccessDeniedException e) {
        return ResponseEntity.ok(ApiResponse.fail(ErrorCode.FORBIDDEN.getCode(), e.getMessage()));
    }

    /**
     * 运行态快照（任意登录用户）。
     *
     * @return 状态
     */
    @GetMapping("/status")
    public ApiResponse<Map<String, Object>> status() {
        return ApiResponse.ok(evaluationService.status(UserContext.currentUserId(), sampler, dispatcher));
    }

    /**
     * 创建评估任务（平台 ADMIN）。
     *
     * @param body taskName/kbId/expId/sampleLimit/note
     * @return 任务视图
     */
    @PostMapping("/task/create")
    public ResponseEntity<ApiResponse<Map<String, Object>>> createTask(@RequestBody Map<String, Object> body) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        String userId = UserContext.currentUserId();
        String taskName = str(body.get("taskName"));
        String kbId = str(body.get("kbId"));
        String expId = str(body.get("expId"));
        String note = str(body.get("note"));
        Integer sampleLimit = body.get("sampleLimit") == null ? null
                : Integer.valueOf(String.valueOf(body.get("sampleLimit")));
        return ResponseEntity.ok(ApiResponse.ok(
                evaluationService.createTask(userId, taskName, kbId, expId, sampleLimit, note)));
    }

    /**
     * 任务列表。
     *
     * @param kbId 可选空间过滤
     * @return 任务列表
     */
    @GetMapping("/task/list")
    public ApiResponse<List<Map<String, Object>>> listTasks(
            @RequestParam(value = "kbId", required = false) String kbId) {
        return ApiResponse.ok(evaluationService.listTasks(UserContext.currentUserId(), kbId));
    }

    /**
     * 停用任务（空间 OWNER/ADMIN）。
     *
     * @param body taskId
     * @return 任务视图
     */
    @PostMapping("/task/stop")
    public ResponseEntity<ApiResponse<Map<String, Object>>> stopTask(@RequestBody Map<String, Object> body) {
        return ResponseEntity.ok(ApiResponse.ok(
                evaluationService.stopTask(UserContext.currentUserId(), longOf(body.get("taskId")))));
    }

    /**
     * 样本分页（空间 READER 及以上）。
     *
     * @param taskId  任务
     * @param version 可选版本过滤
     * @param page    页码（0 起）
     * @param size    页大小
     * @return 分页视图
     */
    @GetMapping("/task/samples")
    public ApiResponse<Map<String, Object>> samples(
            @RequestParam("taskId") Long taskId,
            @RequestParam(value = "version", required = false) String version,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        return ApiResponse.ok(evaluationService.samples(
                UserContext.currentUserId(), taskId, version, page, size));
    }

    /**
     * 分配标注工单（空间 OWNER/ADMIN）。
     *
     * @param body taskId/sampleIds/assignee
     * @return 分配结果
     */
    @PostMapping("/ticket/assign")
    public ResponseEntity<ApiResponse<Map<String, Object>>> assign(@RequestBody Map<String, Object> body) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        List<Long> sampleIds = new ArrayList<>();
        Object raw = body.get("sampleIds");
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                Long id = longOf(item);
                if (id != null) {
                    sampleIds.add(id);
                }
            }
        }
        return ResponseEntity.ok(ApiResponse.ok(evaluationService.assign(
                UserContext.currentUserId(), longOf(body.get("taskId")), sampleIds, str(body.get("assignee")))));
    }

    /**
     * 提交打分（三维 1–5 + 备注 + 坏样本标记）。
     *
     * @param body sampleId/recallScore/precisionScore/usefulnessScore/remark/badSample/badType
     * @return 打分结果 + 样本均值
     */
    @PostMapping("/ticket/submit")
    public ResponseEntity<ApiResponse<Map<String, Object>>> submit(@RequestBody Map<String, Object> body) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        Boolean badSample = body.get("badSample") == null ? null
                : Boolean.valueOf(String.valueOf(body.get("badSample")));
        return ResponseEntity.ok(ApiResponse.ok(evaluationService.submitScore(
                UserContext.currentUserId(),
                longOf(body.get("sampleId")),
                intOf(body.get("recallScore")),
                intOf(body.get("precisionScore")),
                intOf(body.get("usefulnessScore")),
                str(body.get("remark")),
                badSample,
                str(body.get("badType")))));
    }

    /**
     * 我的待标注工单。
     *
     * @return 工单列表
     */
    @GetMapping("/ticket/mine")
    public ApiResponse<List<Map<String, Object>>> myTickets() {
        return ApiResponse.ok(evaluationService.myTickets(UserContext.currentUserId()));
    }

    /**
     * A/B 分组报表。
     *
     * @param taskId 任务（与 kbId 二选一）
     * @param kbId   空间
     * @param expId  实验过滤
     * @return 报表
     */
    @GetMapping("/report")
    public ApiResponse<Map<String, Object>> report(
            @RequestParam(value = "taskId", required = false) Long taskId,
            @RequestParam(value = "kbId", required = false) String kbId,
            @RequestParam(value = "expId", required = false) String expId) {
        return ApiResponse.ok(evaluationService.report(UserContext.currentUserId(), taskId, kbId, expId));
    }

    /**
     * CSV 快照导出（平台 ADMIN；带 UTF-8 BOM）。
     *
     * @param taskId 任务
     * @return text/csv 附件
     */
    @GetMapping("/export")
    public ResponseEntity<byte[]> export(@RequestParam("taskId") Long taskId) {
        String csv = evaluationService.exportCsv(UserContext.currentUserId(), taskId);
        byte[] bytes = evaluationService.csvBytes(csv);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"evaluation-task-" + taskId + ".csv\"")
                .contentType(new MediaType("text", "csv", java.nio.charset.StandardCharsets.UTF_8))
                .body(bytes);
    }

    private ResponseEntity<ApiResponse<Map<String, Object>>> disabled() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(ApiResponse.fail(ErrorCode.INTERNAL_ERROR.getCode(),
                        "评估功能未启用（rag.retrieval.evaluation.enabled=false）"));
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static Long longOf(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return Long.valueOf(String.valueOf(value));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer intOf(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return Integer.valueOf(String.valueOf(value));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
