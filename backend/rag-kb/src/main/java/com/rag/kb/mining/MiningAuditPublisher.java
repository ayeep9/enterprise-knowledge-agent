package com.rag.kb.mining;

import com.rag.agent.toolkit.audit.ToolAuditService;
import com.rag.agent.toolkit.obs.ToolCallRecord;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 挖掘审计实现（P29）：复用 agent_tool_audit，tool_name=kb-mining。
 * <p>查询：GET /internal/tool-audit/list?toolName=kb-mining；失败只 WARN。</p>
 */
@Slf4j
public class MiningAuditPublisher implements MiningAuditSink {

    /** 审计工具名。 */
    public static final String TOOL_NAME = "kb-mining";

    private final ObjectProvider<ToolAuditService> auditService;

    private final boolean enabled;

    public MiningAuditPublisher(ObjectProvider<ToolAuditService> auditService, boolean enabled) {
        this.auditService = auditService;
        this.enabled = enabled;
    }

    @Override
    public void onMining(String kbId, String operator, int total, int hardCases, String detail) {
        publish(operator, "kbId=" + kbId + ",total=" + total + ",hardCases=" + hardCases,
                "event=MINING," + detail);
    }

    @Override
    public void onExport(String kbId, String batchId, String format, int rows, String sha256, String operator) {
        publish(operator, "kbId=" + kbId + ",batchId=" + batchId + ",format=" + format,
                "event=EXPORT,rows=" + rows + ",sha256=" + sha256);
    }

    @Override
    public void onReindex(Long taskId, String kbId, String reason, String operator, String detail) {
        publish(operator, "taskId=" + taskId + ",kbId=" + kbId + ",reason=" + reason,
                "event=REINDEX," + detail);
    }

    private void publish(String operator, String input, String output) {
        if (!enabled) {
            return;
        }
        try {
            ToolAuditService service = auditService == null ? null : auditService.getIfAvailable();
            if (service == null) {
                return;
            }
            service.publish(new ToolCallRecord("mining-" + System.currentTimeMillis(), null, TOOL_NAME,
                    operator == null ? "system" : operator, true, null, null,
                    truncate(input), truncate(output), 0L, System.currentTimeMillis()));
        } catch (Exception e) {
            log.warn("[Mining] 审计发布失败（不影响任务） err={}", e.getMessage());
        }
    }

    private static String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() <= 500 ? s : s.substring(0, 500) + "...";
    }
}
