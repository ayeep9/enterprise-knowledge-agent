package com.rag.kb.diagnose.audit;

import com.rag.agent.toolkit.audit.ToolAuditService;
import com.rag.agent.toolkit.obs.ToolCallRecord;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;

/**
 * ============================================================================
 * 告警审计 AlarmAuditPublisher（P25 交付物 5 / 口令 §三.6）
 * ----------------------------------------------------------------------------
 * 复用 P12 审计表 agent_tool_audit（tool_name=kb-alarm）：
 *   DIAGNOSE_RUN / ALARM_TRIGGERED / ALARM_MERGED / ALARM_SILENCED /
 *   ALARM_RESOLVED / ALARM_SUPPRESSED / ALARM_PUSHED / ALARM_PUSH_FAILED /
 *   ALARM_DROPPED
 * 审计是旁路：任何异常只 WARN，绝不影响诊断与工单写入。
 * ============================================================================
 */
@Slf4j
public class AlarmAuditPublisher {

    /** 审计工具名。 */
    public static final String TOOL_NAME = "kb-alarm";

    /** 诊断轮次。 */
    public static final String DIAGNOSE_RUN = "DIAGNOSE_RUN";
    /** 工单触发。 */
    public static final String ALARM_TRIGGERED = "ALARM_TRIGGERED";
    /** 工单合并去噪。 */
    public static final String ALARM_MERGED = "ALARM_MERGED";
    /** 工单静默。 */
    public static final String ALARM_SILENCED = "ALARM_SILENCED";
    /** 工单已处理。 */
    public static final String ALARM_RESOLVED = "ALARM_RESOLVED";
    /** 工单抑制。 */
    public static final String ALARM_SUPPRESSED = "ALARM_SUPPRESSED";
    /** 推送成功。 */
    public static final String ALARM_PUSHED = "ALARM_PUSHED";
    /** 推送失败。 */
    public static final String ALARM_PUSH_FAILED = "ALARM_PUSH_FAILED";
    /** 达到工单上限丢弃。 */
    public static final String ALARM_DROPPED = "ALARM_DROPPED";

    private final ObjectProvider<ToolAuditService> auditService;

    private final boolean enabled;

    public AlarmAuditPublisher(ObjectProvider<ToolAuditService> auditService, boolean enabled) {
        this.auditService = auditService;
        this.enabled = enabled;
    }

    /**
     * 记录一条审计。
     *
     * @param event     事件
     * @param operator  操作人（诊断轮次为 system）
     * @param ticketId  工单 ID（可空）
     * @param spaceId   空间 ID
     * @param traceId   链路 ID
     * @param success   是否成功（推送失败/丢弃为 false）
     * @param detail    详情
     */
    public void onEvent(String event, String operator, Long ticketId, String spaceId,
                        String traceId, boolean success, String detail) {
        if (!enabled) {
            return;
        }
        try {
            ToolAuditService service = auditService == null ? null : auditService.getIfAvailable();
            if (service == null) {
                return;
            }
            String trace = traceId == null || traceId.isBlank()
                    ? "alarm-" + System.currentTimeMillis() : traceId;
            String input = "ticket=" + ticketId + ",space=" + spaceId + ",event=" + event;
            service.publish(new ToolCallRecord(trace, null, TOOL_NAME,
                    operator == null ? "system" : operator, success,
                    success ? null : event, success ? null : truncate(detail, 500),
                    truncate(input, 500), truncate("detail=" + detail, 500), 0L,
                    System.currentTimeMillis()));
        } catch (Exception e) {
            log.warn("[Diagnose] 审计发布失败（不影响告警） event={} err={}", event, e.getMessage());
        }
    }

    private String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
