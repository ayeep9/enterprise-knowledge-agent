package com.rag.gateway.kb;

import com.rag.common.ApiResponse;
import com.rag.common.context.UserContext;
import com.rag.kb.config.ImportProperties;
import com.rag.kb.pipeline.ImportTaskQueryService;
import com.rag.kb.pipeline.KbImportPipelineService;
import com.rag.kb.pipeline.dto.ImportTaskVO;
import com.rag.kb.mq.KbImportMqConstants;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 导入 API KbImportController（P17，gateway 层）
 * ----------------------------------------------------------------------------
 * POST /api/kb/import/upload          批量上传（multipart part 名 files，可多个）
 * GET  /api/kb/import/tasks           分页查询（kbId/status/traceId/page/size）
 * GET  /api/kb/import/tasks/{taskId}  任务详情
 * POST /api/kb/import/retry/{taskId}  死信重推
 * GET  /api/kb/import/status          运行态快照（配置/计数/队列）
 * 身份一律取认证上下文；越权由 KbImportPermissionAspect 拦为 403。
 * ai.kb.import.enabled=false（Nacos 热刷新）时上传/重推返回 503，查询仍可用。
 * ============================================================================
 */
@RestController
@RequestMapping("/api/kb/import")
public class KbImportController {

    private final KbImportPipelineService pipeline;

    private final ImportTaskQueryService queryService;

    private final ImportProperties props;

    /**
     * Spring 构造注入。
     *
     * @param pipeline     导入流水线
     * @param queryService 任务查询
     * @param props        导入配置
     */
    public KbImportController(KbImportPipelineService pipeline, ImportTaskQueryService queryService,
                              ImportProperties props) {
        this.pipeline = pipeline;
        this.queryService = queryService;
        this.props = props;
    }

    /**
     * 批量上传：校验 → MinIO → 入队，立即返回任务（异步处理）。
     *
     * @param files 文件（part 名 files）
     * @param kbId  知识库空间（可空=个人默认空间）
     * @param title 标题（可空）
     * @return 任务列表
     */
    @PostMapping("/upload")
    public ResponseEntity<ApiResponse<List<ImportTaskVO>>> upload(
            @RequestPart("files") MultipartFile[] files,
            @RequestParam(value = "kbId", required = false) String kbId,
            @RequestParam(value = "title", required = false) String title) {
        if (!pipeline.enabled()) {
            return disabled();
        }
        String userId = UserContext.currentUserId();
        List<ImportTaskVO> items = pipeline.uploadBatch(Arrays.asList(files), kbId, title, userId);
        return ResponseEntity.ok(ApiResponse.ok(items));
    }

    /**
     * 分页查询导入任务。
     *
     * @param kbId    知识库过滤
     * @param status  状态过滤
     * @param traceId 链路过滤
     * @param page    页码（0 起）
     * @param size    每页条数
     * @return 分页结果
     */
    @GetMapping("/tasks")
    public ApiResponse<Map<String, Object>> list(
            @RequestParam(value = "kbId", required = false) String kbId,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "traceId", required = false) String traceId,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        String userId = UserContext.currentUserId();
        return ApiResponse.ok(queryService.list(userId, kbId, status, traceId, page, size,
                props.effectiveMaxPageSize()));
    }

    /**
     * 任务详情。
     *
     * @param taskId 任务 ID
     * @return 任务视图
     */
    @GetMapping("/tasks/{taskId}")
    public ApiResponse<ImportTaskVO> get(@PathVariable("taskId") Long taskId) {
        String userId = UserContext.currentUserId();
        return ApiResponse.ok(queryService.get(taskId, userId));
    }

    /**
     * 死信重推。
     *
     * @param taskId 任务 ID
     * @return 任务视图
     */
    @PostMapping("/retry/{taskId}")
    public ResponseEntity<ApiResponse<ImportTaskVO>> retry(@PathVariable("taskId") Long taskId) {
        if (!pipeline.enabled()) {
            return disabled();
        }
        String userId = UserContext.currentUserId();
        return ResponseEntity.ok(ApiResponse.ok(pipeline.retryDead(taskId, userId)));
    }

    /**
     * 运行态快照。
     *
     * @return 快照
     */
    @GetMapping("/status")
    public ApiResponse<Map<String, Object>> status() {
        Map<String, Object> snapshot = new LinkedHashMap<>(pipeline.snapshot());
        snapshot.put("exchanges", List.of(KbImportMqConstants.EXCHANGE,
                KbImportMqConstants.RETRY_EXCHANGE, KbImportMqConstants.DLX));
        snapshot.put("queues", List.of(KbImportMqConstants.MAIN_QUEUE,
                KbImportMqConstants.RETRY_QUEUE, KbImportMqConstants.DLQ));
        return ApiResponse.ok(snapshot);
    }

    /** 开关关闭时的统一 503 响应。 */
    private <T> ResponseEntity<ApiResponse<T>> disabled() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(ApiResponse.fail(9999, "文档导入功能已关闭（ai.kb.import.enabled=false）"));
    }
}
