package com.rag.agent.metrics;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig;
import org.springframework.boot.actuate.autoconfigure.metrics.MeterRegistryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * ============================================================================
 * 指标导出配置 AgentMetricsConfiguration（P27 交付物 3：actuator 过滤/分桶）
 * ----------------------------------------------------------------------------
 * 1. common tag：application=spring.application.name（网关聚合进程 rag-gateway，
 *    独立 agent 进程 rag-agent），component=agent-engine，便于 Prometheus 按进程拆分；
 * 2. percentiles-histogram：rag.agent.* 计时器输出 _bucket，供 Prometheus
 *    histogram_quantile 计算可跨实例合并的 P95/P99（客户端百分位无法合并）；
 * 3. 噪声过滤：lettuce/rabbitmq/spring.data.repository 等自动指标与双引擎观测无关，
 *    直接 deny，降低时序基数与存储成本。
 * ============================================================================
 */
@Configuration
public class AgentMetricsConfiguration {

    /** 需要直方图桶的指标前缀。 */
    private static final String AGENT_PREFIX = "rag.agent.";

    /** 过滤掉的噪声指标前缀。 */
    private static final String[] NOISE_PREFIXES = {
            "lettuce.", "rabbitmq.", "spring.data.repository.", "spring.data.mongodb."
    };

    /**
     * 公共标签：application + component。
     *
     * @param environment Spring 环境（读取 spring.application.name）
     * @return MeterRegistry 定制器
     */
    @Bean
    public MeterRegistryCustomizer<MeterRegistry> agentMetricsCommonTags(Environment environment) {
        String application = environment.getProperty("spring.application.name", "rag-agent");
        return registry -> registry.config().commonTags(
                "application", application,
                "component", "agent-engine");
    }

    /**
     * 双引擎计时器开启直方图桶 + 客户端分位（P50/P95/P99）。
     *
     * @return MeterFilter
     */
    @Bean
    public MeterFilter agentMetricsHistogramFilter() {
        return new MeterFilter() {
            @Override
            public DistributionStatisticConfig configure(Meter.Id id, DistributionStatisticConfig config) {
                if (id.getName().startsWith(AGENT_PREFIX)) {
                    return DistributionStatisticConfig.builder()
                            .percentilesHistogram(true)
                            .percentiles(0.5d, 0.95d, 0.99d)
                            .build()
                            .merge(config);
                }
                return config;
            }
        };
    }

    /**
     * 过滤与 Agent 观测无关的自动指标，降低时序基数。
     *
     * @return MeterFilter
     */
    @Bean
    public MeterFilter agentMetricsNoiseFilter() {
        return MeterFilter.deny(id -> {
            String name = id.getName();
            for (String prefix : NOISE_PREFIXES) {
                if (name.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        });
    }
}
