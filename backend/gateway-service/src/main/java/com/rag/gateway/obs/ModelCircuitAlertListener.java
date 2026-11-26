package com.rag.gateway.obs;

import com.rag.agent.modelpool.ModelCircuitEvent;
import com.rag.kb.diagnose.AlarmTicketService;
import com.rag.kb.diagnose.rule.RuleFinding;
import com.rag.kb.diagnose.rule.RootCauseType;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 模型熔断告警联动 ModelCircuitAlertListener（P28 交付物 6）
 * ----------------------------------------------------------------------------
 * 监听 {@link ModelCircuitEvent}：仅 OPEN 迁移生成 P25 告警工单
 * （rule=MODEL_CIRCUIT_OPEN，全局作用域，detail 含 engine/model/原因），
 * 工单 links 由 AlarmTicketService 对 MODEL_ 前缀规则追加指标/看板链接。
 * 通过 ObjectProvider 弱依赖 AlarmTicketService：agent-service 独立进程无 rag-kb 时静默跳过。
 * ============================================================================
 */
@Slf4j
@Component
public class ModelCircuitAlertListener {

    /** 告警规则名。 */
    public static final String RULE_CIRCUIT_OPEN = "MODEL_CIRCUIT_OPEN";

    private final ObjectProvider<AlarmTicketService> ticketServiceProvider;

    public ModelCircuitAlertListener(ObjectProvider<AlarmTicketService> ticketServiceProvider) {
        this.ticketServiceProvider = ticketServiceProvider;
    }

    /**
     * 消费熔断事件。
     *
     * @param event 熔断事件
     */
    @EventListener
    public void onCircuitEvent(ModelCircuitEvent event) {
        if (!"OPEN".equals(event.state())) {
            return;
        }
        AlarmTicketService service = ticketServiceProvider.getIfAvailable();
        if (service == null) {
            log.debug("[ModelCircuitAlert] 无 AlarmTicketService（独立 agent 进程），仅记录审计");
            return;
        }
        try {
            String detail = "engine=" + event.engine() + " model=" + event.modelId()
                    + " reason=" + event.reason()
                    + " 指标 /actuator/prometheus，看板 /grafana/d/rag-agent-dual-engine";
            Map<String, Object> result = service.createOrMerge(
                    new RuleFinding(RULE_CIRCUIT_OPEN, RootCauseType.UNKNOWN, RuleFinding.GLOBAL_SCOPE,
                            null, null, null, 1d, 1d, detail, List.of(), event.traceId()),
                    null, event.traceId());
            log.warn("[ModelCircuitAlert] 熔断告警工单 result={} engine={} model={}",
                    result, event.engine(), event.modelId());
        } catch (Exception e) {
            log.warn("[ModelCircuitAlert] 生成告警工单失败（不影响熔断）: {}", e.getMessage());
        }
    }
}
