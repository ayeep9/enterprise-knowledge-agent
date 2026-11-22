package com.rag.kb.audit;

import com.rag.agent.toolkit.audit.ImportAuditStatus;
import com.rag.agent.toolkit.audit.ToolAuditService;
import com.rag.agent.toolkit.obs.ToolCallRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * 导入审计发布器 ImportAuditPublisher（P17）
 * ----------------------------------------------------------------------------
 * 复用 P12 的 agent_tool_audit 表与 ToolAuditService（异步、失败不抛）：
 *   tool_name = kb-import，error_type = 事件名，trace_id = 任务链路 ID，
 *   input_summary = kbId/taskId，output_summary = 事件详情（已截断）。
 * 审计关闭（ai.agent.toolkit.audit.enabled=false）或无该 Bean 时静默跳过。
 * ============================================================================
 */
@Component
public class ImportAuditPublisher {

    private static final Logger log = LoggerFactory.getLogger(ImportAuditPublisher.class);

    /** 审计工具标识（agent_tool_audit.tool_name，≤64）。 */
    public static final String TOOL_NAME = "kb-import";

    private final ObjectProvider<ToolAuditService> auditProvider;

    /**
     * Spring 构造注入。
     *
     * @param auditProvider 审计服务（可能因开关关闭而不存在）
     */
    public ImportAuditPublisher(ObjectProvider<ToolAuditService> auditProvider) {
        this.auditProvider = auditProvider;
    }

    /**
     * 发布一条导入审计事件。
     *
     * @param status    事件类型
     * @param user      操作人
     * @param traceId   链路 ID
     * @param taskId    任务 ID（可空）
     * @param kbId      知识库 ID
     * @param detail    详情（失败原因/分片数等）
     * @param latencyMs 距任务开始的耗时
     */
    public void publish(ImportAuditStatus status, String user, String traceId, Long taskId,
                        String kbId, String detail, long latencyMs) {
        ToolAuditService service = auditProvider.getIfAvailable();
        if (service == null) {
            return;
        }
        String input = truncate("kbId=" + kbId + ",taskId=" + taskId, 500);
        String output = truncate(detail == null ? "" : detail, 1000);
        ToolCallRecord record = new ToolCallRecord(
                traceId,
                null,
                TOOL_NAME,
                user == null || user.isBlank() ? "anonymous" : user,
                status.ok(),
                status.name(),
                status.ok() ? null : truncate(detail, 500),
                input,
                output,
                Math.max(0L, latencyMs),
                System.currentTimeMillis());
        try {
            service.publish(record);
        } catch (Exception e) {
            // 审计绝不阻断导入主链路
            log.warn("[KbImportAudit] 审计发布失败 status={} taskId={}: {}", status, taskId, e.getMessage());
        }
    }

    /** 截断到指定长度。 */
    private String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
