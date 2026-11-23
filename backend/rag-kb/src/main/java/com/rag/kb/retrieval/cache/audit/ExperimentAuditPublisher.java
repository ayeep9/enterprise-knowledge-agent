package com.rag.kb.retrieval.cache.audit;

import com.rag.agent.toolkit.audit.ToolAuditService;
import com.rag.agent.toolkit.obs.ToolCallRecord;
import com.rag.rag.retrieve.experiment.ExperimentAuditSink;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * 实验审计 ExperimentAuditPublisher（P22 交付物 9，门禁⑥）
 * ----------------------------------------------------------------------------
 * 复用 P12 工具审计表 agent_tool_audit（tool_name=kb-experiment），与
 * kb-import / kb-recycle / kb-space / kb-retrieval-cache / kb-fusion-strategy 并列。
 *
 * 记录事件：实验创建/更新/切量/启停/一键关闭/覆盖复位，input 段记录
 * 「旧占比 → 新占比」，output 段记录 event + expId + 操作人 + 细节。
 *
 * 查询：GET /internal/tool-audit/list?toolName=kb-experiment
 *
 * 分层理由同 P21：审计依赖 agent-toolkit，rag-service 不依赖审计模块，
 * 由同时依赖两者的 rag-kb 作为审计出口。
 * ============================================================================
 */
@Slf4j
@Component
public class ExperimentAuditPublisher implements ExperimentAuditSink {

    /** 审计工具名。 */
    public static final String TOOL_NAME = "kb-experiment";

    /** 审计记录里的调用方（实验变更来自管理接口/Nacos 下发）。 */
    public static final String SOURCE_USER = "admin";

    private final ObjectProvider<ToolAuditService> auditService;

    /**
     * 构造注入。
     *
     * @param auditService 工具审计服务（可缺失：单测/裁剪部署）
     */
    public ExperimentAuditPublisher(ObjectProvider<ToolAuditService> auditService) {
        this.auditService = auditService;
    }

    @Override
    public void onExperimentChanged(String event, String expId, Integer oldPercent, Integer newPercent, String detail) {
        try {
            ToolAuditService service = auditService == null ? null : auditService.getIfAvailable();
            if (service == null) {
                return;
            }
            String traceId = "experiment-" + System.currentTimeMillis();
            String input = "oldPercent=" + oldPercent + ",newPercent=" + newPercent;
            String output = "event=" + event + ",expId=" + expId + ",detail=" + detail;
            service.publish(new ToolCallRecord(
                    traceId, null, TOOL_NAME, SOURCE_USER, true,
                    null, null, truncate(input), truncate(output), 0L, System.currentTimeMillis()));
            log.info("[Experiment] 审计已记录 event={} expId={} percent {} -> {} traceId={}",
                    event, expId, oldPercent, newPercent, traceId);
        } catch (Exception e) {
            log.warn("[Experiment] 审计发布失败（不影响检索与管理接口） event={} err={}", event, e.getMessage());
        }
    }

    /** 截断到 300 字符（审计列长度友好）。 */
    private String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() <= 300 ? s : s.substring(0, 300) + "...";
    }
}
