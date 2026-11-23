package com.rag.gateway.kb;

import com.rag.common.ApiResponse;
import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.context.UserContext;
import com.rag.kb.space.rbac.KbRbacService;
import com.rag.rag.retrieve.strategy.FusionAuditSink;
import com.rag.rag.retrieve.strategy.FusionMetrics;
import com.rag.rag.retrieve.strategy.FusionParam;
import com.rag.rag.retrieve.strategy.RetrievalFusionSettings;
import com.rag.rag.retrieve.strategy.RetrievalFusionStrategyFactory;
import com.rag.rag.retrieve.strategy.config.RetrievalFusionProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 融合策略管理 API KbFusionStrategyController（P21 交付物 7，gateway 层）
 * ----------------------------------------------------------------------------
 * GET  /api/kb/fusion-strategy/list     可用策略 + 当前灰度启用列表 + 别名表（任意登录用户可读）
 * GET  /api/kb/fusion-strategy/current  当前生效策略与全部参数 + 缓存签名（任意登录用户可读）
 * POST /api/kb/fusion-strategy/switch?name=&reason=
 *                                       策略切换**申请**：校验策略存在/未被灰度禁用，
 *                                       写审计 SWITCH_REQUESTED，返回应下发的 Nacos 键值对
 *                                       （需平台管理员；本接口不改配置，改配置只有 Nacos 一条路径）
 *
 * 为什么不在线改配置：P21 硬约束是「所有权重/超参支持 Nacos 热刷新」，配置的唯一真源是 Nacos；
 * 若接口直接改内存/库，会与 Nacos 下一次推送互相覆盖，造成「配置漂移」。故接口只做
 * 「校验 + 审计 + 给出应下发键值」，实际下发由运维/控制台完成（ADR-14 §6 有说明）。
 *
 * 权限：读依赖登录态；写用 {@link KbRbacService#isPlatformAdmin(String)}（融合策略是全局配置，
 * 不属于任何空间，故不适用 P19 的 @RequireKbRole 空间角色）。
 * 降级：`rag.retrieval.fusion.enabled=false` 时所有写接口 503，读接口仍返回「SPI 未启用」。
 * ============================================================================
 */
@RestController
@RequestMapping("/api/kb/fusion-strategy")
public class KbFusionStrategyController {

    /** 策略名在 Nacos 中的推荐键（门禁①的写法）。 */
    public static final String NACOS_STRATEGY_KEY = RetrievalFusionSettings.KEY_NAME;

    private final ObjectProvider<RetrievalFusionStrategyFactory> factoryProvider;

    private final RetrievalFusionProperties properties;

    private final KbRbacService rbac;

    private final ObjectProvider<FusionAuditSink> auditSink;

    private final ObjectProvider<FusionMetrics> metrics;

    /**
     * 兼容构造器（单测用，无指标快照）。
     *
     * @param factoryProvider 策略工厂（可缺失）
     * @param properties      配置（总开关/指标开关）
     * @param rbac            平台管理员判定
     * @param auditSink       审计出口（可缺失）
     */
    public KbFusionStrategyController(ObjectProvider<RetrievalFusionStrategyFactory> factoryProvider,
                                      RetrievalFusionProperties properties,
                                      KbRbacService rbac,
                                      ObjectProvider<FusionAuditSink> auditSink) {
        this(factoryProvider, properties, rbac, auditSink, null);
    }

    /**
     * 构造注入。工厂用 ObjectProvider：`fusion.enabled=false` 时容器里没有该 Bean。
     *
     * @param factoryProvider 策略工厂（可缺失）
     * @param properties      配置（总开关/指标开关）
     * @param rbac            平台管理员判定
     * @param auditSink       审计出口（可缺失）
     * @param metrics         指标快照（可缺失，门禁④）
     */
    @Autowired
    public KbFusionStrategyController(ObjectProvider<RetrievalFusionStrategyFactory> factoryProvider,
                                      RetrievalFusionProperties properties,
                                      KbRbacService rbac,
                                      ObjectProvider<FusionAuditSink> auditSink,
                                      ObjectProvider<FusionMetrics> metrics) {
        this.factoryProvider = factoryProvider;
        this.properties = properties;
        this.rbac = rbac;
        this.auditSink = auditSink;
        this.metrics = metrics;
    }

    /**
     * 可用策略清单（门禁①⑥：灰度禁用后 enabled 列表立即变化）。
     *
     * @return available / enabled / aliases / current
     */
    @GetMapping("/list")
    public ApiResponse<Map<String, Object>> list() {
        Map<String, Object> body = new LinkedHashMap<>();
        RetrievalFusionStrategyFactory factory = factoryProvider.getIfAvailable();
        if (factory == null) {
            body.put("spiEnabled", false);
            body.put("available", List.of());
            body.put("enabled", List.of());
            body.put("aliases", RetrievalFusionSettings.aliases());
            body.put("current", null);
            body.put("note", "rag.retrieval.fusion.enabled=false（SPI 未装配，检索走 P8 基线融合）");
            return ApiResponse.ok(body);
        }
        body.put("spiEnabled", true);
        body.put("available", factory.available());
        body.put("enabled", factory.enabled());
        body.put("aliases", RetrievalFusionSettings.aliases());
        body.put("current", view(factory.currentParam()));
        return ApiResponse.ok(body);
    }

    /**
     * 当前生效策略与参数（门禁②：改 Nacos 后此处立即反映新值）。
     *
     * @return 参数快照 + 签名
     */
    @GetMapping("/current")
    public ApiResponse<Map<String, Object>> current() {
        RetrievalFusionStrategyFactory factory = factoryProvider.getIfAvailable();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("spiEnabled", factory != null);
        body.put("metricsEnabled", properties.isMetricsEnabled());
        body.put("baseline", "rrf(P8): score = Σ 1/(k+rank)");
        if (factory == null) {
            body.put("note", "rag.retrieval.fusion.enabled=false（SPI 未装配，检索走 P8 基线融合）");
            return ApiResponse.ok(body);
        }
        FusionParam p = factory.currentParam();
        body.put("current", view(p));
        body.put("signature", p.signature());
        body.put("supported", factory.supports(p.name()));
        FusionMetrics m = metrics == null ? null : metrics.getIfAvailable();
        body.put("metrics", m == null ? Map.of("available", false) : m.snapshot());
        return ApiResponse.ok(body);
    }

    /**
     * 策略切换申请（ADMIN）：校验 + 审计 + 返回应下发的 Nacos 键值。
     *
     * @param name   目标策略名（rrf / linear-weight / raw，支持别名）
     * @param reason 变更原因（进审计，可为空）
     * @return 申请结果与下发指引
     */
    @PostMapping("/switch")
    public ResponseEntity<ApiResponse<Map<String, Object>>> switchStrategy(
            @RequestParam("name") String name,
            @RequestParam(value = "reason", required = false) String reason) {
        RetrievalFusionStrategyFactory factory = factoryProvider.getIfAvailable();
        if (factory == null || !properties.isEnabled()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(ApiResponse.fail(ErrorCode.INTERNAL_ERROR.getCode(),
                            "融合策略 SPI 未启用（rag.retrieval.fusion.enabled=false），无需切换"));
        }
        String userId = UserContext.currentUserId();
        if (!rbac.isPlatformAdmin(userId)) {
            throw new BizException(ErrorCode.FORBIDDEN, "切换全局融合策略需要平台管理员权限");
        }
        String canonical = RetrievalFusionSettings.canonical(name);
        if (!factory.supports(canonical)) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "未知融合策略 " + name + "，可用=" + factory.available());
        }
        FusionParam now = factory.currentParam();
        if (!now.enabled(canonical)) {
            throw new BizException(ErrorCode.FORBIDDEN,
                    "策略 " + canonical + " 已被灰度禁用（enabled-strategies=" + now.enabledStrategies() + "）");
        }
        FusionParam target = new FusionParam(canonical, now.rrfK(), now.vectorWeight(),
                now.bm25Weight(), now.normalize(), now.enabledStrategies());
        String traceId = "fusion-switch-" + System.currentTimeMillis();
        try {
            FusionAuditSink sink = auditSink.getIfAvailable();
            if (sink != null) {
                sink.onFusionConfigChanged("SWITCH_REQUESTED", now.signature(), target.signature(), target);
            }
        } catch (Exception ignored) {
            // 审计失败不影响申请返回
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requested", name);
        body.put("canonical", canonical);
        body.put("currentStrategy", now.name());
        body.put("targetSignature", target.signature());
        body.put("traceId", traceId);
        body.put("nacosKey", NACOS_STRATEGY_KEY);
        body.put("nacosValue", canonical);
        body.put("applied", false);
        body.put("reason", reason == null ? "" : reason);
        body.put("note", "本接口只做校验与审计；实际切换请向 Nacos 下发 " + NACOS_STRATEGY_KEY
                + "=" + canonical + "（下一次检索即生效，无需重启）");
        return ResponseEntity.ok(ApiResponse.ok(body));
    }

    /** 参数视图（字段名与 yml 键一一对应，便于对照）。 */
    private Map<String, Object> view(FusionParam p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("strategy", p.name());
        m.put("rrfK", p.rrfK());
        m.put("vectorWeight", p.vectorWeight());
        m.put("bm25Weight", p.bm25Weight());
        m.put("normalize", p.normalize());
        m.put("enabledStrategies", p.enabledStrategies());
        m.put("signature", p.signature());
        return m;
    }
}
