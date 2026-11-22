package com.rag.kb.space.audit;

import com.rag.agent.toolkit.audit.ToolAuditService;
import com.rag.agent.toolkit.obs.ToolCallRecord;
import com.rag.kb.config.KbSpaceProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * 空间审计发布器 SpaceAuditPublisher（P19）
 * ----------------------------------------------------------------------------
 * 复用 P12 agent_tool_audit 表与 ToolAuditService（异步、失败不抛）：
 *   tool_name = kb-space，error_type = 事件名；
 *   input_summary  = spaceId=...,role=...,target=...
 *   output_summary = 事件详情（含配额值/失败原因，已脱敏截断）。
 * ai.kb.space.audit-enabled=false 或审计组件不存在时静默跳过。
 * ============================================================================
 */
@Component
public class SpaceAuditPublisher {

    private static final Logger log = LoggerFactory.getLogger(SpaceAuditPublisher.class);

    /** 审计工具标识（agent_tool_audit.tool_name，≤64）。 */
    public static final String TOOL_NAME = "kb-space";

    private final ObjectProvider<ToolAuditService> auditProvider;

    private final KbSpaceProperties properties;

    /**
     * Spring 构造注入。
     *
     * @param auditProvider 审计服务（可能因开关关闭而不存在）
     * @param properties    空间配置
     */
    public SpaceAuditPublisher(ObjectProvider<ToolAuditService> auditProvider, KbSpaceProperties properties) {
        this.auditProvider = auditProvider;
        this.properties = properties;
    }

    /**
     * 发布一条空间审计事件。
     *
     * @param event   事件
     * @param user    操作人
     * @param traceId 链路 ID（可空）
     * @param kbId    空间 ID
     * @param role    操作时的角色（可空）
     * @param target  目标用户/文档（可空）
     * @param detail  详情
     */
    public void publish(SpaceAuditEvent event, String user, String traceId, String kbId,
                        String role, String target, String detail) {
        if (!properties.isAuditEnabled()) {
            return;
        }
        ToolAuditService service = auditProvider.getIfAvailable();
        if (service == null) {
            return;
        }
        String input = truncate("spaceId=" + kbId + ",role=" + role + (target == null ? "" : ",target=" + target), 500);
        String output = truncate(detail == null ? "" : detail, 1000);
        ToolCallRecord record = new ToolCallRecord(
                traceId,
                null,
                TOOL_NAME,
                user == null || user.isBlank() ? "anonymous" : user,
                event.ok(),
                event.name(),
                event.ok() ? null : truncate(detail, 500),
                input,
                output,
                0L,
                System.currentTimeMillis());
        try {
            service.publish(record);
        } catch (Exception e) {
            log.warn("[KbSpaceAudit] 审计发布失败 event={} spaceId={}: {}", event, kbId, e.getMessage());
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
