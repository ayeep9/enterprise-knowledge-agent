package com.rag.agent.modelpool;

import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * 熔断事件审计监听 ModelRouteAuditListener（P28）
 * ----------------------------------------------------------------------------
 * 把 {@link ModelCircuitEvent} 落审计表：OPEN → CIRCUIT_OPEN，CLOSED →
 * CIRCUIT_CLOSE，HALF_OPEN → CIRCUIT_HALF_OPEN（各状态迁移均留痕，可回溯）。
 * ============================================================================
 */
@Component
public class ModelRouteAuditListener {

    private final ModelRouteAuditService auditService;

    public ModelRouteAuditListener(ModelRouteAuditService auditService) {
        this.auditService = auditService;
    }

    /**
     * 消费熔断状态事件。
     *
     * @param event 事件
     */
    @EventListener
    public void onCircuitEvent(ModelCircuitEvent event) {
        String type = switch (event.state()) {
            case "OPEN" -> ModelRouteAuditService.CIRCUIT_OPEN;
            case "CLOSED" -> ModelRouteAuditService.CIRCUIT_CLOSE;
            default -> ModelRouteAuditService.CIRCUIT_HALF_OPEN;
        };
        auditService.record(type, event.engine(), event.modelId(),
                "state=" + event.state() + " reason=" + event.reason(), event.traceId());
    }
}
