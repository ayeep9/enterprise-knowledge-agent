package com.rag.agent.modelpool;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 模型路由配置读取 ModelRouteSettings（P28 交付物 4 的运行时门面）
 * ----------------------------------------------------------------------------
 * 设计要点：
 *   1. 用 Binder 每秒重绑一次 rag.model.route.*，Nacos 刷新后 1s 内生效（门禁① 4s 要求）；
 *      不引入 @RefreshScope 代理，避免路由热点路径上的代理与重绑抖动。
 *   2. 配置缺失/绑定失败 → 返回默认对象（enabled=true、pools 空），行为等价于原有单模型直连。
 *   3. 该 Bean 在 gateway 聚合进程与 agent-service 独立进程内都会装配（同包扫描）。
 * ============================================================================
 */
@Slf4j
@Component
public class ModelRouteSettings {

    /** 路由总开关键。 */
    public static final String KEY_ENABLED = "rag.model.route.enabled";

    /** 重绑最小间隔（毫秒）。 */
    private static final long CACHE_TTL_MS = 1000L;

    private final Environment environment;

    private final Binder binder;

    private volatile ModelPoolProperties cached;

    private volatile long cachedAt;

    public ModelRouteSettings(Environment environment) {
        this.environment = environment;
        this.binder = Binder.get(environment);
    }

    /**
     * 当前配置快照（最多 1s 陈旧）。
     *
     * @return 模型池配置
     */
    public ModelPoolProperties current() {
        long now = System.currentTimeMillis();
        ModelPoolProperties snapshot = cached;
        if (snapshot != null && now - cachedAt < CACHE_TTL_MS) {
            return snapshot;
        }
        synchronized (this) {
            if (cached != null && now - cachedAt < CACHE_TTL_MS) {
                return cached;
            }
            cached = bind();
            cachedAt = now;
            return cached;
        }
    }

    /** 绑定失败兜底：返回默认配置（等价关闭池化、单模型直连）。 */
    private ModelPoolProperties bind() {
        try {
            return binder.bind("rag.model.route", Bindable.of(ModelPoolProperties.class))
                    .orElseGet(ModelPoolProperties::new);
        } catch (Exception e) {
            log.warn("[ModelRoute] 模型池配置绑定失败，按默认单模型直连: {}", e.getMessage());
            return new ModelPoolProperties();
        }
    }

    /**
     * 路由是否开启（实时读配置，软回滚开关）。
     *
     * @return true = 开启路由层
     */
    public boolean enabled() {
        return current().isEnabled();
    }

    /**
     * 指定引擎的模型列表（只读视图）。
     *
     * @param engine 引擎名
     * @return 模型列表；未配置返回空列表
     */
    public List<ModelPoolProperties.ModelEndpoint> pool(String engine) {
        Map<String, List<ModelPoolProperties.ModelEndpoint>> pools = current().getPools();
        if (pools == null) {
            return Collections.emptyList();
        }
        List<ModelPoolProperties.ModelEndpoint> list = pools.get(engine);
        return list == null ? Collections.emptyList() : new ArrayList<>(list);
    }

    /**
     * 熔断参数。
     *
     * @return 熔断配置
     */
    public ModelPoolProperties.Breaker breaker() {
        ModelPoolProperties.Breaker b = current().getBreaker();
        return b == null ? new ModelPoolProperties.Breaker() : b;
    }

    /**
     * 固定路由规则。
     *
     * @return 规则列表
     */
    public List<ModelPoolProperties.StickyRule> stickyRules() {
        List<ModelPoolProperties.StickyRule> rules = current().getSticky();
        return rules == null ? Collections.emptyList() : rules;
    }

    /**
     * 健康探测周期（秒，最小 5）。
     *
     * @return 周期秒数
     */
    public int healthIntervalSeconds() {
        return Math.max(5, current().getHealthIntervalSeconds());
    }

    /**
     * 暴露 Environment（运维接口回显生效配置用）。
     *
     * @return 环境
     */
    public Environment environment() {
        return environment;
    }
}
