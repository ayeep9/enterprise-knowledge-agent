package com.rag.agent.modelpool;

import com.rag.common.entity.ModelRouteEventEntity;
import com.rag.common.repository.ModelRouteEventRepository;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 模型路由审计 ModelRouteAuditService（P28 交付物 5：审计埋点）
 * ----------------------------------------------------------------------------
 * 写 rag_model_route_event（V15）+ 结构化日志（含 traceId）；数据库不可用时只打日志，
 * 绝不因为审计失败影响路由主流程。
 * ============================================================================
 */
@Slf4j
@Service
public class ModelRouteAuditService {

    /** 熔断打开。 */
    public static final String CIRCUIT_OPEN = "CIRCUIT_OPEN";
    /** 熔断闭合。 */
    public static final String CIRCUIT_CLOSE = "CIRCUIT_CLOSE";
    /** 进入半开。 */
    public static final String CIRCUIT_HALF_OPEN = "CIRCUIT_HALF_OPEN";
    /** 手动切流。 */
    public static final String MANUAL_SWITCH = "MANUAL_SWITCH";
    /** 健康探测失败。 */
    public static final String HEALTH_DOWN = "HEALTH_DOWN";

    private final ObjectProvider<ModelRouteEventRepository> repositoryProvider;

    public ModelRouteAuditService(ObjectProvider<ModelRouteEventRepository> repositoryProvider) {
        this.repositoryProvider = repositoryProvider;
    }

    /**
     * 记录一条审计事件。
     *
     * @param eventType 事件类型
     * @param engine    引擎
     * @param modelId   模型
     * @param detail    详情
     * @param traceId   链路 id（可空，空则取 MDC）
     */
    public void record(String eventType, String engine, String modelId, String detail, String traceId) {
        String trace = traceId == null || traceId.isBlank() ? MDC.get("traceId") : traceId;
        log.info("[ModelAudit] type={} engine={} model={} detail={} traceId={}",
                eventType, engine, modelId, detail, trace);
        ModelRouteEventRepository repo = repositoryProvider.getIfAvailable();
        if (repo == null) {
            return;
        }
        try {
            ModelRouteEventEntity e = new ModelRouteEventEntity();
            e.setEventType(eventType);
            e.setEngineMode(engine);
            e.setModelId(modelId);
            e.setDetail(detail);
            e.setTraceId(trace);
            e.setCreateTime(LocalDateTime.now());
            repo.save(e);
        } catch (Exception ex) {
            log.warn("[ModelAudit] 审计落库失败（不影响路由）: {}", ex.getMessage());
        }
    }

    /**
     * 最近事件（运维接口）。
     *
     * @return 事件列表
     */
    public List<Map<String, Object>> recent() {
        ModelRouteEventRepository repo = repositoryProvider.getIfAvailable();
        if (repo == null) {
            return List.of();
        }
        try {
            return repo.findTop50ByOrderByIdDesc().stream().map(e -> {
                java.util.LinkedHashMap<String, Object> m = new java.util.LinkedHashMap<>();
                m.put("id", e.getId());
                m.put("eventType", e.getEventType());
                m.put("engine", e.getEngineMode());
                m.put("modelId", e.getModelId());
                m.put("detail", e.getDetail());
                m.put("traceId", e.getTraceId());
                m.put("createTime", e.getCreateTime() == null ? null : e.getCreateTime().toString());
                return (Map<String, Object>) m;
            }).toList();
        } catch (Exception ex) {
            log.warn("[ModelAudit] 查询审计失败: {}", ex.getMessage());
            return List.of();
        }
    }
}
