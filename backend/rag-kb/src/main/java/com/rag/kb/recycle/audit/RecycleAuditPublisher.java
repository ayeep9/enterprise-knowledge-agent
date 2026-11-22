package com.rag.kb.recycle.audit;

import com.rag.agent.toolkit.audit.ImportAuditStatus;
import com.rag.agent.toolkit.audit.ToolAuditService;
import com.rag.agent.toolkit.obs.ToolCallRecord;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * ============================================================================
 * 回收站审计发布器 RecycleAuditPublisher（P18）
 * ----------------------------------------------------------------------------
 * 复用 P12 工具审计（agent_tool_audit）通道，tool_name=kb-recycle：
 *   事件：RECYCLED / RESTORED / PURGED / SNAPSHOT_CREATED / SNAPSHOT_ROLLBACK
 *        / CLEAN_FAILED / CLEAN_RETRY / DENIED
 *   维度：traceId + kbId + docId（写入 input_summary，便于按文档检索）
 * 审计链路不可用/异常时只告警，绝不阻断主业务。
 * ============================================================================
 */
@Slf4j
@Component
public class RecycleAuditPublisher {

    /** 审计工具名（写入 agent_tool_audit.tool_name）。 */
    public static final String TOOL_NAME = "kb-recycle";

    private final ObjectProvider<ToolAuditService> auditService;

    public RecycleAuditPublisher(ObjectProvider<ToolAuditService> auditService) {
        this.auditService = auditService;
    }

    /**
     * 发布一条回收站审计事件。
     *
     * @param status    事件类型
     * @param user      操作人
     * @param traceId   链路 ID
     * @param kbId      知识库空间
     * @param docId     文档 ID
     * @param detail    事件详情（失败时为错误信息）
     * @param latencyMs 耗时（毫秒）
     */
    public void publish(ImportAuditStatus status, String user, String traceId, String kbId, Long docId,
                        String detail, long latencyMs) {
        if (status == null) {
            return;
        }
        try {
            ToolAuditService service = auditService.getIfAvailable();
            if (service == null) {
                log.debug("[KbRecycleAudit] 审计服务不可用，跳过事件 {} docId={}", status, docId);
                return;
            }
            String input = "kbId=" + (kbId == null ? "-" : kbId) + ",docId=" + (docId == null ? "-" : docId);
            String output = detail == null ? status.name() : truncate(detail, 500);
            ToolCallRecord record = new ToolCallRecord(
                    traceId == null ? "recycle-" + System.currentTimeMillis() : traceId,
                    null,
                    TOOL_NAME,
                    user == null ? "system" : user,
                    status.ok(),
                    status.name(),
                    status.ok() ? null : truncate(detail, 500),
                    input,
                    output,
                    Math.max(0L, latencyMs),
                    System.currentTimeMillis());
            service.publish(record);
        } catch (Throwable e) {
            log.warn("[KbRecycleAudit] 审计事件发布失败（不影响业务） status={} docId={} err={}",
                    status, docId, e.toString());
        }
    }

    private String truncate(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max) + "...";
    }
}
