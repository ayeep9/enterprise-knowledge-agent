package com.rag.gateway.kb;

import com.rag.common.ApiResponse;
import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.context.UserContext;
import com.rag.kb.space.rbac.KbRbacService;
import com.rag.rag.retrieve.experiment.ExperimentAuditSink;
import com.rag.rag.retrieve.experiment.ExperimentMetrics;
import com.rag.rag.retrieve.experiment.ExperimentOverrides;
import com.rag.rag.retrieve.experiment.ExperimentRoute;
import com.rag.rag.retrieve.experiment.ExperimentValidator;
import com.rag.rag.retrieve.experiment.RetrievalExperimentProperties;
import com.rag.rag.retrieve.experiment.RetrievalExperimentRouter;
import com.rag.rag.retrieve.experiment.model.ExperimentSpec;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 检索实验管理 API KbExperimentController（P22 交付物 7，gateway 层）
 * ----------------------------------------------------------------------------
 * GET  /api/kb/experiment/list                 实验清单 + 校验拒绝项 + 在线覆盖 + 指标（登录可读）
 * GET  /api/kb/experiment/current?kbId=&query= 预演「该空间 + 该问句」命中哪个版本（登录可读）
 * POST /api/kb/experiment/update?expId=&trafficPercent=&enabled=
 *                                              在线切量/启停（平台 ADMIN）
 * POST /api/kb/experiment/stop?expId=          停用单实验（平台 ADMIN）
 * POST /api/kb/experiment/stop-all             一键关闭全部实验（平台 ADMIN）
 * POST /api/kb/experiment/reset-overrides      清空在线覆盖，回到 Nacos 配置（平台 ADMIN）
 *
 * 为什么接口写内存覆盖而不是直接改 Nacos（与 P21 同构）：配置唯一真源是 Nacos，
 * 接口若回写会与运维下一次推送互相覆盖；但「一键关闭实验」必须能即时验证，
 * 因此写进程内覆盖 + 审计留痕，Nacos 由运维落盘持久化（ADR-15 §6）。
 *
 * 权限（门禁⑥）：写接口先判 {@link KbRbacService#isPlatformAdmin(String)}（READER/MEMBER 直接 403），
 * 再判框架开关；读接口任意登录用户可用。删除实验不做物理删除，只停用（保留审计与指标 lineage）。
 * ============================================================================
 */
@RestController
@RequestMapping("/api/kb/experiment")
public class KbExperimentController {

    private final ObjectProvider<RetrievalExperimentRouter> routerProvider;

    private final ObjectProvider<RetrievalExperimentProperties> propertiesProvider;

    private final ObjectProvider<ExperimentOverrides> overridesProvider;

    private final ObjectProvider<ExperimentValidator> validatorProvider;

    private final ObjectProvider<ExperimentAuditSink> auditSinkProvider;

    private final ObjectProvider<ExperimentMetrics> metricsProvider;

    private final KbRbacService rbac;

    /**
     * 构造注入。全部用 ObjectProvider：实验装配缺失（裁剪部署/切片测试）时接口降级为 503 而不是启动失败。
     *
     * @param routerProvider     流量路由器
     * @param propertiesProvider 实验配置
     * @param overridesProvider  在线覆盖
     * @param validatorProvider  校验器
     * @param auditSinkProvider  审计出口
     * @param metricsProvider    指标
     * @param rbac               平台管理员判定
     */
    @Autowired
    public KbExperimentController(ObjectProvider<RetrievalExperimentRouter> routerProvider,
                                  ObjectProvider<RetrievalExperimentProperties> propertiesProvider,
                                  ObjectProvider<ExperimentOverrides> overridesProvider,
                                  ObjectProvider<ExperimentValidator> validatorProvider,
                                  ObjectProvider<ExperimentAuditSink> auditSinkProvider,
                                  ObjectProvider<ExperimentMetrics> metricsProvider,
                                  KbRbacService rbac) {
        this.routerProvider = routerProvider;
        this.propertiesProvider = propertiesProvider;
        this.overridesProvider = overridesProvider;
        this.validatorProvider = validatorProvider;
        this.auditSinkProvider = auditSinkProvider;
        this.metricsProvider = metricsProvider;
        this.rbac = rbac;
    }

    /**
     * 实验清单（门禁④：冲突实验出现在 rejected 里）。
     *
     * @return 配置概览 + 已接受实验（含在线覆盖后的生效值）+ 拒绝项 + 指标
     */
    @GetMapping("/list")
    public ApiResponse<Map<String, Object>> list() {
        RetrievalExperimentProperties props = propertiesProvider.getIfAvailable();
        Map<String, Object> body = new LinkedHashMap<>();
        if (props == null) {
            body.put("configured", false);
            body.put("note", "实验装配缺失（rag-service 的 experiment 包未在扫描范围内）");
            return ApiResponse.ok(body);
        }
        ExperimentOverrides overrides = overridesProvider.getIfAvailable();
        ExperimentValidator validator = validatorProvider.getIfAvailable();
        ExperimentValidator.Result result = validator == null
                ? new ExperimentValidator.Result(List.of(), List.of(), "") : validator.validate(props.experimentsOrEmpty());
        body.put("configured", true);
        body.put("enabled", props.isEnabled());
        body.put("bucketBy", props.getBucketBy());
        body.put("metricsEnabled", props.isMetricsEnabled());
        body.put("auditEnabled", props.isAuditEnabled());
        body.put("maxVariants", props.getMaxVariants());
        body.put("stoppedAll", overrides != null && overrides.isStoppedAll());
        body.put("overrides", overrides == null ? Map.of() : overrides.snapshot());

        List<Map<String, Object>> experiments = new ArrayList<>();
        for (ExperimentSpec spec : result.accepted()) {
            Map<String, Object> view = new LinkedHashMap<>(spec.toView());
            if (overrides != null) {
                Integer oPercent = overrides.percentOf(spec.getExpId());
                Boolean oEnabled = overrides.enabledOf(spec.getExpId());
                view.put("overridePercent", oPercent);
                view.put("overrideEnabled", oEnabled);
                view.put("effectivePercent", oPercent == null ? spec.effectivePercent() : clampPercent(oPercent));
                view.put("effectiveEnabled", oEnabled == null ? spec.isEnabled() : oEnabled);
            }
            experiments.add(view);
        }
        body.put("experiments", experiments);

        List<Map<String, Object>> rejected = new ArrayList<>();
        for (ExperimentValidator.Reject r : result.rejected()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("expId", r.expId());
            row.put("reason", r.reason());
            rejected.add(row);
        }
        body.put("rejected", rejected);

        ExperimentMetrics metrics = metricsProvider == null ? null : metricsProvider.getIfAvailable();
        body.put("metrics", metrics == null ? Map.of("available", false) : metrics.snapshot());
        return ApiResponse.ok(body);
    }

    /**
     * 预演当前空间 + 问句命中的版本（门禁①③：验证 30% 分流与签名差异）。
     *
     * @param kbId  知识库空间 ID
     * @param query 问句（为空时按空间分桶 b=query 的空串，仍稳定）
     * @return 路由结果（baseline/expId/version/signature/生效参数）
     */
    @GetMapping("/current")
    public ApiResponse<Map<String, Object>> current(
            @RequestParam("kbId") String kbId,
            @RequestParam(value = "query", required = false) String query) {
        RetrievalExperimentRouter router = routerProvider.getIfAvailable();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("kbId", kbId);
        body.put("query", query);
        if (router == null) {
            body.put("available", false);
            return ApiResponse.ok(body);
        }
        ExperimentRoute route = router.preview(kbId, query);
        body.put("available", true);
        body.put("route", route.toView());
        body.put("baseline", route.baseline());
        body.put("label", route.label());
        body.put("experimentSignature", route.experimentSignature());
        RetrievalExperimentProperties props = propertiesProvider.getIfAvailable();
        if (props != null) {
            ExperimentSpec spec = props.find(route.expId());
            body.put("configuredPercent", spec == null ? null : spec.effectivePercent());
            body.put("configuredBucketBy", spec == null ? props.getBucketBy() : spec.getBucketBy());
        }
        return ApiResponse.ok(body);
    }

    /**
     * 在线切量/启停（ADMIN）。
     *
     * @param expId          实验 ID
     * @param trafficPercent 新占比 0–100（null=不改）
     * @param enabled        新开关（null=不改）
     * @return 生效的覆盖项
     */
    @PostMapping("/update")
    public ResponseEntity<ApiResponse<Map<String, Object>>> update(
            @RequestParam("expId") String expId,
            @RequestParam(value = "trafficPercent", required = false) Integer trafficPercent,
            @RequestParam(value = "enabled", required = false) Boolean enabled) {
        String userId = requireAdmin();
        ResponseEntity<ApiResponse<Map<String, Object>>> unavailable = unavailableIfDisabled();
        if (unavailable != null) {
            return unavailable;
        }
        RetrievalExperimentProperties props = propertiesProvider.getIfAvailable();
        ExperimentSpec spec = props.find(expId);
        if (spec == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "实验不存在：" + expId);
        }
        if (trafficPercent != null && (trafficPercent < 0 || trafficPercent > 100)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "trafficPercent 必须在 0-100：" + trafficPercent);
        }
        if (trafficPercent == null && enabled == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "trafficPercent 与 enabled 至少提供一个");
        }
        ExperimentOverrides overrides = overridesProvider.getIfAvailable();
        // 注意三元表达式不能混用 int 与 Integer：会按 int 提升并在 percentOf 返回 null 时拆箱 NPE
        Integer oldPercent = overrides == null ? Integer.valueOf(spec.effectivePercent()) : overrides.percentOf(expId);
        if (oldPercent == null) {
            oldPercent = spec.effectivePercent();
        }
        if (overrides != null) {
            overrides.update(expId, trafficPercent, enabled);
        }
        Integer effectivePercent = overrides == null ? trafficPercent : overrides.percentOf(expId);
        audit(props, "EXPERIMENT_UPDATED", expId, oldPercent,
                trafficPercent == null ? effectivePercent : trafficPercent,
                "operator=" + userId + ",enabled=" + enabled + ",source=api");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("expId", expId);
        body.put("oldPercent", oldPercent);
        body.put("trafficPercent", trafficPercent);
        body.put("enabled", enabled);
        body.put("overrides", overrides == null ? Map.of() : overrides.snapshot());
        body.put("applied", true);
        body.put("note", "已写进程内覆盖（即时生效）；持久化请向 Nacos 下发 "
                + "rag.retrieval.experiment.experiments 中该实验的 trafficPercent/enabled");
        return ResponseEntity.ok(ApiResponse.ok(body));
    }

    /**
     * 停用单实验（ADMIN；该实验下所有空间立即回基线）。
     *
     * @param expId 实验 ID
     * @return 结果
     */
    @PostMapping("/stop")
    public ResponseEntity<ApiResponse<Map<String, Object>>> stop(@RequestParam("expId") String expId) {
        String userId = requireAdmin();
        ExperimentOverrides overrides = overridesProvider.getIfAvailable();
        if (overrides == null) {
            return unavailable("实验装配缺失（ExperimentOverrides 未装配）");
        }
        RetrievalExperimentProperties props = propertiesProvider.getIfAvailable();
        Integer oldPercent = overrides.percentOf(expId);
        overrides.stop(expId);
        audit(props, "EXPERIMENT_STOPPED", expId, oldPercent, oldPercent, "operator=" + userId + ",source=api");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("expId", expId);
        body.put("stopped", true);
        body.put("overrides", overrides.snapshot());
        return ResponseEntity.ok(ApiResponse.ok(body));
    }

    /**
     * 一键关闭全部实验（ADMIN；框架级旁路，检索立即回 P21 行为）。
     *
     * @return 结果
     */
    @PostMapping("/stop-all")
    public ResponseEntity<ApiResponse<Map<String, Object>>> stopAll() {
        String userId = requireAdmin();
        ExperimentOverrides overrides = overridesProvider.getIfAvailable();
        if (overrides == null) {
            return unavailable("实验装配缺失（ExperimentOverrides 未装配）");
        }
        overrides.stopAll();
        audit(propertiesProvider.getIfAvailable(), "EXPERIMENT_STOPPED_ALL", "all", null, null,
                "operator=" + userId + ",source=api");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("stoppedAll", true);
        body.put("note", "全部实验已旁路，检索回到基线；/reset-overrides 或重启可恢复");
        return ResponseEntity.ok(ApiResponse.ok(body));
    }

    /**
     * 清空在线覆盖（ADMIN；恢复以 Nacos 配置为准）。
     *
     * @return 结果
     */
    @PostMapping("/reset-overrides")
    public ResponseEntity<ApiResponse<Map<String, Object>>> resetOverrides() {
        String userId = requireAdmin();
        ExperimentOverrides overrides = overridesProvider.getIfAvailable();
        if (overrides == null) {
            return unavailable("实验装配缺失（ExperimentOverrides 未装配）");
        }
        overrides.reset();
        audit(propertiesProvider.getIfAvailable(), "EXPERIMENT_OVERRIDES_RESET", "all", null, null,
                "operator=" + userId + ",source=api");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("reset", true);
        body.put("overrides", Map.of());
        return ResponseEntity.ok(ApiResponse.ok(body));
    }

    /** 平台管理员校验（READER/MEMBER → 403）。 */
    private String requireAdmin() {
        String userId = UserContext.currentUserId();
        if (!rbac.isPlatformAdmin(userId)) {
            throw new BizException(ErrorCode.FORBIDDEN, "检索实验管理需要平台管理员权限");
        }
        return userId == null ? "unknown" : userId;
    }

    /** 框架未开启时写接口 503（null=已开启）。 */
    private ResponseEntity<ApiResponse<Map<String, Object>>> unavailableIfDisabled() {
        RetrievalExperimentProperties props = propertiesProvider.getIfAvailable();
        if (props == null || !props.isEnabled()) {
            return unavailable("实验框架未启用（rag.retrieval.experiment.enabled=false），请先在 Nacos 开启");
        }
        return null;
    }

    private ResponseEntity<ApiResponse<Map<String, Object>>> unavailable(String message) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(ApiResponse.fail(ErrorCode.INTERNAL_ERROR.getCode(), message));
    }

    /** 审计（开关关闭/出口缺失/异常时静默，绝不影响接口返回）。 */
    private void audit(RetrievalExperimentProperties props, String event, String expId,
                       Integer oldPercent, Integer newPercent, String detail) {
        if (props != null && !props.isAuditEnabled()) {
            return;
        }
        try {
            ExperimentAuditSink sink = auditSinkProvider == null ? null : auditSinkProvider.getIfAvailable();
            if (sink != null) {
                sink.onExperimentChanged(event, expId, oldPercent, newPercent, detail);
            }
        } catch (Exception ignored) {
            // 审计失败不影响管理接口
        }
    }

    private static int clampPercent(int percent) {
        return Math.max(0, Math.min(100, percent));
    }
}
