package com.rag.gateway.kb;

import com.rag.common.ApiResponse;
import com.rag.common.ErrorCode;
import com.rag.common.context.UserContext;
import com.rag.kb.feedback.UserFeedbackService;
import com.rag.kb.feedback.model.FeedbackSubmitRequest;
import com.rag.kb.pipeline.KbAccessDeniedException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * ============================================================================
 * 用户反馈接口 KbUserFeedbackController（P24 交付物 5）
 * ----------------------------------------------------------------------------
 *   POST /api/kb/feedback/submit            提交单轮问答反馈（旁路，不阻塞会话）
 *   GET  /api/kb/feedback/list              空间反馈汇总/我的反馈（权限见服务层）
 *   GET  /api/kb/feedback/sample-backlog    待回流样本统计（EDITOR+）
 *   GET  /api/kb/feedback/status            运行态（开关/队列/指标）
 *
 * 越权统一 200 + code=1003（与 P23 评估接口一致，避免全局异常处理器把
 * KbAccessDeniedException 翻成 HTTP 403）。
 * ============================================================================
 */
@Slf4j
@RestController("kbUserFeedbackController")
@RequestMapping("/api/kb/feedback")
public class KbUserFeedbackController {

    private final UserFeedbackService feedbackService;

    /**
     * 构造。
     *
     * @param feedbackService 反馈服务
     */
    public KbUserFeedbackController(UserFeedbackService feedbackService) {
        this.feedbackService = feedbackService;
    }

    /**
     * 提交反馈。
     *
     * @param request 请求
     * @return 受理结果
     */
    @PostMapping("/submit")
    public ApiResponse<Map<String, Object>> submit(@RequestBody FeedbackSubmitRequest request) {
        String userId = UserContext.currentUserId();
        return ApiResponse.ok(feedbackService.submit(userId, request == null ? null : request.toFeedback()));
    }

    /**
     * 反馈列表 / 空间汇总。
     *
     * @param kbId      空间（可空）
     * @param sessionId 会话过滤（非管理员必填）
     * @param type      反馈类型过滤
     * @param page      页码（0 起）
     * @param size      页大小
     * @return 分页视图
     */
    @GetMapping("/list")
    public ApiResponse<Map<String, Object>> list(@RequestParam(required = false) String kbId,
                                                 @RequestParam(required = false) String sessionId,
                                                 @RequestParam(required = false) String type,
                                                 @RequestParam(defaultValue = "0") int page,
                                                 @RequestParam(defaultValue = "20") int size) {
        String userId = UserContext.currentUserId();
        return ApiResponse.ok(feedbackService.list(userId, kbId, sessionId, type, page, size));
    }

    /**
     * 待回流样本统计。
     *
     * @param kbId 空间
     * @return 统计
     */
    @GetMapping("/sample-backlog")
    public ApiResponse<Map<String, Object>> backlog(@RequestParam String kbId) {
        return ApiResponse.ok(feedbackService.backlog(UserContext.currentUserId(), kbId));
    }

    /**
     * 运行态。
     *
     * @return 状态
     */
    @GetMapping("/status")
    public ApiResponse<Map<String, Object>> status() {
        return ApiResponse.ok(feedbackService.status(UserContext.currentUserId()));
    }

    /**
     * 越权 → 200 + 1003。
     *
     * @param e 越权异常
     * @return 失败响应
     */
    @ExceptionHandler(KbAccessDeniedException.class)
    public ResponseEntity<ApiResponse<Void>> denied(KbAccessDeniedException e) {
        log.info("[Feedback] 越权访问被拒: {}", e.getMessage());
        return ResponseEntity.ok(ApiResponse.fail(ErrorCode.FORBIDDEN.getCode(), e.getMessage()));
    }
}
