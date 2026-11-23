package com.rag.kb.feedback.audit;

import com.rag.agent.toolkit.audit.ToolAuditService;
import com.rag.agent.toolkit.obs.ToolCallRecord;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * 反馈审计 FeedbackAuditPublisher（P24，交付物 7）
 * ----------------------------------------------------------------------------
 * 复用 P12 审计表 agent_tool_audit，tool_name=kb-feedback：
 *   GET /internal/tool-audit/list?toolName=kb-feedback
 * 失败只 WARN（审计是旁路，绝不影响反馈提交）。
 * ============================================================================
 */
@Slf4j
@Component
public class FeedbackAuditPublisher implements FeedbackAuditSink {

    /** 审计工具名。 */
    public static final String TOOL_NAME = "kb-feedback";

    /** 重试失败事件（审计标记 success=false）。 */
    public static final String RETRY_FAILED_EVENT = "FEEDBACK_RETRY_FAILED";

    private final ObjectProvider<ToolAuditService> auditService;

    public FeedbackAuditPublisher(ObjectProvider<ToolAuditService> auditService) {
        this.auditService = auditService;
    }

    @Override
    public void onEvent(String event, String operator, String kbId, Long sessionId, String messageId,
                        String traceId, String detail) {
        try {
            ToolAuditService service = auditService == null ? null : auditService.getIfAvailable();
            if (service == null) {
                return;
            }
            String trace = traceId == null || traceId.isBlank()
                    ? "feedback-" + System.currentTimeMillis() : traceId;
            String input = "kb=" + kbId + ",session=" + sessionId + ",message=" + messageId
                    + ",operator=" + operator;
            String output = "event=" + event + ",detail=" + detail;
            // 重试失败事件标记为失败，便于 /internal/tool-audit/list?success=false 过滤排查
            boolean failed = RETRY_FAILED_EVENT.equals(event);
            service.publish(new ToolCallRecord(trace, sessionId, TOOL_NAME,
                    operator == null ? "unknown" : operator, !failed,
                    failed ? event : null, failed ? truncate(detail, 500) : null,
                    truncate(input, 500), truncate(output, 500), 0L, System.currentTimeMillis()));
            log.info("[Feedback] 审计已记录 event={} kb={} session={} operator={}",
                    event, kbId, sessionId, operator);
        } catch (Exception e) {
            log.warn("[Feedback] 审计发布失败（不影响反馈） event={} err={}", event, e.getMessage());
        }
    }

    private String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
