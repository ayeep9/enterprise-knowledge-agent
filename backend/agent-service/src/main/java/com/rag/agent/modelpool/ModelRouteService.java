package com.rag.agent.modelpool;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * ============================================================================
 * 模型路由服务 ModelRouteService（P28 交付物 2 的策略实现）
 * ----------------------------------------------------------------------------
 * 决策顺序（硬约束 5：先染色、再路由、再调用）：
 *   1. 路由关闭 → disabled，沿用原有默认模型（软回滚）；
 *   2. 运维手动切换 → manual（最高优先级，运维兜底）；
 *   3. 固定/标签路由命中（用户/会话/空间）→ sticky；
 *   4. 健康 + 熔断放行的模型按权重随机 → ok（门禁③ 70/30）；
 *   5. 全部熔断 → 按 priority 降级 → degraded；全部不健康 → degraded。
 * 两套引擎各自从 pools[engine] 取模型，互不影响（门禁②）。
 * ============================================================================
 */
@Slf4j
@Service
public class ModelRouteService {

    /** 路由状态常量。 */
    public static final String STATUS_OK = "ok";
    /** 固定/标签路由命中。 */
    public static final String STATUS_STICKY = "sticky";
    /** 运维手动切换。 */
    public static final String STATUS_MANUAL = "manual";
    /** 主模型熔断后切备用。 */
    public static final String STATUS_FALLBACK = "fallback";
    /** 全部熔断/不健康的降级。 */
    public static final String STATUS_DEGRADED = "degraded";
    /** 路由关闭。 */
    public static final String STATUS_DISABLED = "disabled";
    /** 引擎未配置模型池。 */
    public static final String STATUS_DEFAULT = "default";

    private final ModelRouteSettings settings;

    private final ModelPoolRegistry registry;

    private final ModelCircuitBreaker breaker;

    public ModelRouteService(ModelRouteSettings settings, ModelPoolRegistry registry,
                             ModelCircuitBreaker breaker) {
        this.settings = settings;
        this.registry = registry;
        this.breaker = breaker;
    }

    /**
     * 为指定引擎选择模型。
     *
     * @param engine 引擎名
     * @return 路由决策（routed=false 表示沿用默认模型）
     */
    public RouteDecision decide(String engine) {
        ModelPoolProperties conf = settings.current();
        if (!conf.isEnabled()) {
            return RouteDecision.passthrough(engine, STATUS_DISABLED, "路由开关关闭");
        }
        List<ModelPoolProperties.ModelEndpoint> pool = settings.pool(engine);
        if (pool.isEmpty()) {
            return RouteDecision.passthrough(engine, STATUS_DEFAULT, "引擎未配置模型池");
        }
        String manual = registry.manualOverride(engine);
        if (manual != null) {
            ModelPoolProperties.ModelEndpoint ep = find(pool, manual);
            if (ep != null) {
                return new RouteDecision(engine, ep.getId(), ep.getProvider(), ep, STATUS_MANUAL, "运维手动切换", true);
            }
        }
        ModelRouteContext.Ctx ctx = ModelRouteContext.current();
        ModelPoolProperties.ModelEndpoint sticky = matchSticky(conf.getSticky(), pool, ctx);
        if (sticky != null) {
            if (breaker.allowRequest(engine, sticky.getId())) {
                return new RouteDecision(engine, sticky.getId(), sticky.getProvider(), sticky,
                        STATUS_STICKY, "标签路由命中", true);
            }
            log.info("[ModelRoute] 标签路由目标已熔断 engine={} model={}，转权重分流", engine, sticky.getId());
        }
        List<ModelPoolProperties.ModelEndpoint> healthy = new ArrayList<>();
        for (ModelPoolProperties.ModelEndpoint ep : pool) {
            if (ep.getWeight() <= 0) {
                continue;
            }
            if (!registry.isAvailable(engine, ep.getId())) {
                continue;
            }
            if (!breaker.allowRequest(engine, ep.getId())) {
                continue;
            }
            healthy.add(ep);
        }
        if (!healthy.isEmpty()) {
            ModelPoolProperties.ModelEndpoint chosen = weightedPick(healthy);
            return new RouteDecision(engine, chosen.getId(), chosen.getProvider(), chosen,
                    STATUS_OK, "权重分流", true);
        }
        ModelPoolProperties.ModelEndpoint degraded = byPriority(pool);
        if (degraded != null) {
            log.warn("[ModelRoute] 模型全部熔断/不健康，降级使用 engine={} model={}", engine, degraded.getId());
            return new RouteDecision(engine, degraded.getId(), degraded.getProvider(), degraded,
                    STATUS_DEGRADED, "全部熔断/不健康，按优先级降级", true);
        }
        return RouteDecision.passthrough(engine, STATUS_DEFAULT, "模型池为空");
    }

    /**
     * 主选模型调用失败后的备用模型选择（排除已失败模型）。
     *
     * @param engine         引擎
     * @param excludeModelId 已失败模型 id
     * @return 备用决策；无可用返回 null
     */
    public RouteDecision decideFallback(String engine, String excludeModelId) {
        if (!settings.current().isEnabled()) {
            return null;
        }
        List<ModelPoolProperties.ModelEndpoint> pool = settings.pool(engine);
        List<ModelPoolProperties.ModelEndpoint> candidates = new ArrayList<>();
        for (ModelPoolProperties.ModelEndpoint ep : pool) {
            if (ep.getId() == null || ep.getId().equals(excludeModelId)) {
                continue;
            }
            if (!registry.isAvailable(engine, ep.getId()) || !breaker.allowRequest(engine, ep.getId())) {
                continue;
            }
            candidates.add(ep);
        }
        ModelPoolProperties.ModelEndpoint chosen = candidates.isEmpty()
                ? null : byPriority(candidates);
        if (chosen == null) {
            return null;
        }
        return new RouteDecision(engine, chosen.getId(), chosen.getProvider(), chosen,
                STATUS_FALLBACK, "主模型失败，自动切备用", true);
    }

    /** 固定/标签路由匹配。 */
    private ModelPoolProperties.ModelEndpoint matchSticky(List<ModelPoolProperties.StickyRule> rules,
                                                          List<ModelPoolProperties.ModelEndpoint> pool,
                                                          ModelRouteContext.Ctx ctx) {
        if (rules == null || rules.isEmpty()) {
            return null;
        }
        for (ModelPoolProperties.StickyRule rule : rules) {
            if (rule.getModelId() == null || rule.getModelId().isBlank()) {
                continue;
            }
            boolean hit = contains(rule.getUserIds(), ctx.userId())
                    || contains(rule.getSessionIds(), ctx.sessionId())
                    || contains(rule.getSpaces(), ctx.spaceId());
            if (hit) {
                ModelPoolProperties.ModelEndpoint ep = find(pool, rule.getModelId());
                if (ep != null) {
                    return ep;
                }
            }
        }
        return null;
    }

    private boolean contains(List<String> values, String actual) {
        if (values == null || values.isEmpty() || actual == null) {
            return false;
        }
        return values.contains(actual);
    }

    /** 权重随机。 */
    private ModelPoolProperties.ModelEndpoint weightedPick(List<ModelPoolProperties.ModelEndpoint> list) {
        int total = list.stream().mapToInt(e -> Math.max(0, e.getWeight())).sum();
        if (total <= 0) {
            return list.get(0);
        }
        int hit = ThreadLocalRandom.current().nextInt(total);
        int cursor = 0;
        for (ModelPoolProperties.ModelEndpoint ep : list) {
            cursor += Math.max(0, ep.getWeight());
            if (hit < cursor) {
                return ep;
            }
        }
        return list.get(list.size() - 1);
    }

    private ModelPoolProperties.ModelEndpoint byPriority(List<ModelPoolProperties.ModelEndpoint> list) {
        return list.stream()
                .min(Comparator.comparingInt(ModelPoolProperties.ModelEndpoint::getPriority))
                .orElse(null);
    }

    private ModelPoolProperties.ModelEndpoint find(List<ModelPoolProperties.ModelEndpoint> pool, String id) {
        for (ModelPoolProperties.ModelEndpoint ep : pool) {
            if (id.equals(ep.getId())) {
                return ep;
            }
        }
        return null;
    }
}
