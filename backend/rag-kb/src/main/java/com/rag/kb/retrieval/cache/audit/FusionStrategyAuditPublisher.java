package com.rag.kb.retrieval.cache.audit;

import com.rag.agent.toolkit.audit.ToolAuditService;
import com.rag.agent.toolkit.obs.ToolCallRecord;
import com.rag.rag.retrieve.strategy.FusionAuditSink;
import com.rag.rag.retrieve.strategy.FusionParam;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * 融合策略审计 FusionStrategyAuditPublisher（P21 交付物 10，门禁⑩）
 * ----------------------------------------------------------------------------
 * 复用 P12 的工具审计表 agent_tool_audit（tool_name=kb-fusion-strategy），记录
 * 「策略切换 / 参数变更」事件，携带 traceId、作用域（全局 all）、操作人（nacos=配置中心下发）。
 *
 * 查询方式：GET /internal/tool-audit/list?toolName=kb-fusion-strategy
 *
 * 为什么由 rag-kb 实现而不是 rag-service：审计依赖 agent-toolkit，而 rag-service 不依赖
 * 审计模块（分层：服务 → 工具包 → 通用）。rag-kb 同时依赖两者，作为「审计出口」最合适，
 * 也让 rag-service 保持对审计零依赖（单测可用空实现）。
 * ============================================================================
 */
@Slf4j
@Component
public class FusionStrategyAuditPublisher implements FusionAuditSink {

    /** 审计工具名（与 kb-import / kb-recycle / kb-space / kb-retrieval-cache 并列）。 */
    public static final String TOOL_NAME = "kb-fusion-strategy";

    /** 配置下发来源（Nacos / 环境变量 / yml，审计里统一记为 nacos 以便检索）。 */
    public static final String SOURCE_USER = "nacos";

    private final ObjectProvider<ToolAuditService> auditService;

    /**
     * 构造注入。
     *
     * @param auditService 工具审计服务（可缺失：单测/裁剪部署）
     */
    public FusionStrategyAuditPublisher(ObjectProvider<ToolAuditService> auditService) {
        this.auditService = auditService;
    }

    @Override
    public void onFusionConfigChanged(String event, String oldSignature, String newSignature, FusionParam param) {
        try {
            ToolAuditService service = auditService == null ? null : auditService.getIfAvailable();
            if (service == null) {
                return;
            }
            String traceId = "fusion-" + System.currentTimeMillis();
            String input = "old=" + oldSignature + ",new=" + newSignature;
            String output = "event=" + event + ",param=" + (param == null ? "null" : param.describe())
                    + ",scope=all";
            service.publish(new ToolCallRecord(
                    traceId, null, TOOL_NAME, SOURCE_USER, true,
                    null, null, truncate(input), truncate(output), 0L, System.currentTimeMillis()));
            log.info("[FusionStrategy] 审计已记录 event={} traceId={} signature {} -> {}",
                    event, traceId, oldSignature, newSignature);
        } catch (Exception e) {
            log.warn("[FusionStrategy] 审计发布失败（不影响检索与热刷新） event={} err={}", event, e.getMessage());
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
