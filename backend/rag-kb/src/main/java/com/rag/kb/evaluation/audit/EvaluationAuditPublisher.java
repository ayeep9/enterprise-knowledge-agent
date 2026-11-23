package com.rag.kb.evaluation.audit;

import com.rag.agent.toolkit.audit.ToolAuditService;
import com.rag.agent.toolkit.obs.ToolCallRecord;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * 评估审计 EvaluationAuditPublisher（P23 交付物 9）
 * ----------------------------------------------------------------------------
 * 复用 P12 审计表 agent_tool_audit，tool_name=kb-evaluation，
 * 与 kb-import / kb-recycle / kb-space / kb-retrieval-cache / kb-fusion-strategy /
 * kb-experiment 并列，查询：
 *   GET /internal/tool-audit/list?toolName=kb-evaluation
 *
 * 失败只 WARN，不影响评估接口（审计是旁路）。
 * ============================================================================
 */
@Slf4j
@Component
public class EvaluationAuditPublisher implements EvaluationAuditSink {

    /** 审计工具名。 */
    public static final String TOOL_NAME = "kb-evaluation";

    private final ObjectProvider<ToolAuditService> auditService;

    public EvaluationAuditPublisher(ObjectProvider<ToolAuditService> auditService) {
        this.auditService = auditService;
    }

    @Override
    public void onEvent(String event, Long taskId, Long sampleId, String operator, String detail) {
        try {
            ToolAuditService service = auditService == null ? null : auditService.getIfAvailable();
            if (service == null) {
                return;
            }
            String traceId = "evaluation-" + System.currentTimeMillis();
            String input = "taskId=" + taskId + ",sampleId=" + sampleId + ",operator=" + operator;
            String output = "event=" + event + ",detail=" + detail;
            service.publish(new ToolCallRecord(
                    traceId, null, TOOL_NAME, operator == null ? "unknown" : operator, true,
                    null, null, truncate(input), truncate(output), 0L, System.currentTimeMillis()));
            log.info("[Evaluation] 审计已记录 event={} taskId={} sampleId={} operator={}",
                    event, taskId, sampleId, operator);
        } catch (Exception e) {
            log.warn("[Evaluation] 审计发布失败（不影响评估接口） event={} err={}", event, e.getMessage());
        }
    }

    private String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() <= 300 ? s : s.substring(0, 300) + "...";
    }
}
