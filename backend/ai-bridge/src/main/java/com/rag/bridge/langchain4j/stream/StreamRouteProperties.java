package com.rag.bridge.langchain4j.stream;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * P16 流式路由与调试配置 StreamRouteProperties（ai.agent.stream.*）
 * ----------------------------------------------------------------------------
 * 与 P15 StreamProperties 同前缀但职责分离（Spring 允许同前缀多绑定类）：
 *   legacy-route.enabled       旧 /api/chat/stream 路由开关（true=保持原有逻辑；false=返回降级提示）
 *   legacy-route.fallback-message 关闭旧路由时的提示文案（可配置）
 *   debug.enabled              /internal/stream-debug/** 调试面板总开关（false → 403）
 *   debug.max-entries          内存中保留的流条数上限（环形淘汰，默认 200）
 *   debug.list-limit           列表接口单次最大返回条数（默认 50）
 *   stress.max-concurrency     压测脚本允许的最大并发（脚本读取，服务端不强制）
 *
 * 所有键均支持 Nacos 热刷新：绑定类由 @EnableConfigurationProperties 注册，
 * 消费方每次请求实时读取，不做启动期缓存（门禁④）。
 * ============================================================================
 */
@ConfigurationProperties(prefix = "ai.agent.stream")
public class StreamRouteProperties {

    /** 旧流式路由与降级提示。 */
    private LegacyRoute legacyRoute = new LegacyRoute();

    /** 调试观测面板。 */
    private Debug debug = new Debug();

    /** 压测参数。 */
    private Stress stress = new Stress();

    public LegacyRoute getLegacyRoute() {
        return legacyRoute;
    }

    public void setLegacyRoute(LegacyRoute legacyRoute) {
        this.legacyRoute = legacyRoute == null ? new LegacyRoute() : legacyRoute;
    }

    public Debug getDebug() {
        return debug;
    }

    public void setDebug(Debug debug) {
        this.debug = debug == null ? new Debug() : debug;
    }

    public Stress getStress() {
        return stress;
    }

    public void setStress(Stress stress) {
        this.stress = stress == null ? new Stress() : stress;
    }

    /**
     * 旧路由当前是否放行（热读）。
     *
     * @return true=旧接口按原有逻辑执行
     */
    public boolean legacyRouteEnabled() {
        return legacyRoute.isEnabled();
    }

    /**
     * 调试面板当前是否开启（热读）。
     *
     * @return true=可访问 /internal/stream-debug/**
     */
    public boolean debugEnabled() {
        return debug.isEnabled();
    }

    /**
     * 生效的保留条数（10–2000）。
     *
     * @return clamp 后条数
     */
    public int clampedMaxEntries() {
        return Math.min(2000, Math.max(10, debug.getMaxEntries()));
    }

    /**
     * 生效的列表上限（1–200）。
     *
     * @return clamp 后条数
     */
    public int clampedListLimit() {
        return Math.min(200, Math.max(1, debug.getListLimit()));
    }

    /**
     * 生效的压测并发提示值（1–64）。
     *
     * @return clamp 后并发数
     */
    public int clampedStressConcurrency() {
        return Math.min(64, Math.max(1, stress.getMaxConcurrency()));
    }

    /**
     * 旧流式路由配置。
     */
    public static class LegacyRoute {

        /** 是否保留旧 /api/chat/stream（false=关闭并返回降级提示）。 */
        private boolean enabled = true;

        /** 关闭时的提示文案。 */
        private String fallbackMessage =
                "旧流式接口已关闭（ai.agent.stream.legacy-route.enabled=false），请改用 /internal/agent/stream/chat";

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getFallbackMessage() {
            return fallbackMessage;
        }

        public void setFallbackMessage(String fallbackMessage) {
            this.fallbackMessage = fallbackMessage;
        }
    }

    /**
     * 调试面板配置。
     */
    public static class Debug {

        /** 面板总开关。 */
        private boolean enabled = true;

        /** 内存保留流条数上限。 */
        private int maxEntries = 200;

        /** 列表接口单次上限。 */
        private int listLimit = 50;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getMaxEntries() {
            return maxEntries;
        }

        public void setMaxEntries(int maxEntries) {
            this.maxEntries = maxEntries;
        }

        public int getListLimit() {
            return listLimit;
        }

        public void setListLimit(int listLimit) {
            this.listLimit = listLimit;
        }
    }

    /**
     * 压测参数（由 scripts/stream-stress-test.ps1 读取）。
     */
    public static class Stress {

        /** 建议最大并发流数。 */
        private int maxConcurrency = 8;

        public int getMaxConcurrency() {
            return maxConcurrency;
        }

        public void setMaxConcurrency(int maxConcurrency) {
            this.maxConcurrency = maxConcurrency;
        }
    }
}
