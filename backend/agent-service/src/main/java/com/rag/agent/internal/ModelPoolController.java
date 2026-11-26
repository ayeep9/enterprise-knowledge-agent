package com.rag.agent.internal;

import com.rag.agent.modelpool.ModelPoolRegistry;
import com.rag.agent.modelpool.ModelRouteAuditService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 模型池运维接口 ModelPoolController（P28 交付物 5）
 * ----------------------------------------------------------------------------
 * 契约（仅 /internal/**，由 InternalAuthFilter 校验 X-Internal-Token）：
 *   GET  /internal/model-pool/list           池内模型 + 健康 + 熔断 + 权重 + 手动覆盖
 *   GET  /internal/model-pool/audit          最近 50 条路由审计事件
 *   POST /internal/model-pool/manual-switch  手动切流 {engine, modelId, operator, reason}
 *   POST /internal/model-pool/probe          立即执行健康探测
 * 权限管控：内部 token + operator 必填（审计留痕）；modelId 传空表示清除手动覆盖。
 * ============================================================================
 */
@Slf4j
@RestController
@RequestMapping("/internal/model-pool")
public class ModelPoolController {

    private final ModelPoolRegistry registry;

    private final ModelRouteAuditService auditService;

    public ModelPoolController(ModelPoolRegistry registry, ModelRouteAuditService auditService) {
        this.registry = registry;
        this.auditService = auditService;
    }

    /**
     * 模型池全量视图。
     *
     * @return 池 + 健康 + 熔断
     */
    @GetMapping("/list")
    public Map<String, Object> list() {
        return registry.describe();
    }

    /**
     * 最近路由审计事件。
     *
     * @return 事件列表
     */
    @GetMapping("/audit")
    public Map<String, Object> audit() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("events", auditService.recent());
        return out;
    }

    /**
     * 手动切流。
     *
     * @param body {engine, modelId, operator, reason}
     * @return 切换结果
     */
    @PostMapping("/manual-switch")
    public Map<String, Object> manualSwitch(@RequestBody Map<String, Object> body) {
        String engine = str(body.get("engine"));
        String modelId = str(body.get("modelId"));
        String operator = str(body.get("operator"));
        String reason = str(body.get("reason"));
        Map<String, Object> out = new LinkedHashMap<>();
        if (engine == null || operator == null) {
            out.put("changed", false);
            out.put("error", "engine 与 operator 必填（运维操作需留痕）");
            return out;
        }
        out.putAll(registry.manualSwitch(engine, modelId, operator, reason == null ? "" : reason));
        log.info("[ModelPool] manual-switch 请求 engine={} modelId={} operator={} result={}",
                engine, modelId, operator, out.get("changed"));
        return out;
    }

    /**
     * 立即健康探测。
     *
     * @return 探测后视图
     */
    @PostMapping("/probe")
    public Map<String, Object> probe() {
        registry.forceProbe();
        return registry.describe();
    }

    private String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }
}
