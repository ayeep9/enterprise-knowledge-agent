package com.rag.kb.retrieval.cache.audit;

import com.rag.agent.toolkit.audit.ToolAuditService;
import com.rag.agent.toolkit.obs.ToolCallRecord;
import com.rag.kb.config.RetrievalCacheProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * 检索缓存审计 CacheAuditPublisher（P20，门禁⑦）
 * ----------------------------------------------------------------------------
 * 复用 P12 的工具审计表 agent_tool_audit（tool_name=kb-retrieval-cache），
 * 记录「手动清空缓存 / 预热提交 / 预热失败」三类管理动作，携带 spaceId 与 traceId，
 * 可直接用 GET /internal/tool-audit/list?toolName=kb-retrieval-cache 查询。
 *
 * 审计是旁路：任何异常只 warn，不影响缓存与检索主链路（与 P12 语义一致）。
 * ============================================================================
 */
@Slf4j
@Component
public class CacheAuditPublisher {

    /** 审计工具名（与 kb-import / kb-recycle / kb-space 并列）。 */
    public static final String TOOL_NAME = "kb-retrieval-cache";

    private final RetrievalCacheProperties properties;

    private final ObjectProvider<ToolAuditService> auditService;

    /**
     * 构造注入。
     *
     * @param properties   缓存配置（audit-enabled 热开关）
     * @param auditService 工具审计服务（可缺失：单测/裁剪场景）
     */
    public CacheAuditPublisher(RetrievalCacheProperties properties,
                               ObjectProvider<ToolAuditService> auditService) {
        this.properties = properties;
        this.auditService = auditService;
    }

    /**
     * 发布一条缓存管理审计。
     *
     * @param event   事件名（INVALIDATE_SPACE / INVALIDATE_ALL / PREHEAT_SUBMIT / PREHEAT_FAILED）
     * @param userId  操作人
     * @param kbId    空间 ID（全局操作为 "all"）
     * @param traceId 链路 ID
     * @param ok      是否成功
     * @param detail  详情（脱敏后摘要）
     */
    public void publish(String event, String userId, String kbId, String traceId, boolean ok, String detail) {
        if (properties == null || !properties.isAuditEnabled()) {
            return;
        }
        try {
            ToolAuditService service = auditService.getIfAvailable();
            if (service == null) {
                return;
            }
            String space = (kbId == null || kbId.isBlank()) ? "all" : kbId;
            String trace = (traceId == null || traceId.isBlank()) ? "cache-" + System.nanoTime() : traceId;
            service.publish(new ToolCallRecord(
                    trace, null, TOOL_NAME, userId == null ? "anonymous" : userId, ok,
                    ok ? null : event.toUpperCase(),
                    ok ? null : truncate(detail),
                    "event=" + event + ",kbId=" + space,
                    truncate(detail), 0L, System.currentTimeMillis()));
            log.info("[RetrievalCache] 审计 event={} kbId={} user={} ok={} traceId={}", event, space, userId, ok, trace);
        } catch (Exception e) {
            log.warn("[RetrievalCache] 审计发布失败（不影响主链路） event={} err={}", event, e.getMessage());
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
