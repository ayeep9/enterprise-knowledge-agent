package com.rag.rag.retrieve.strategy.config;

import com.rag.rag.retrieve.strategy.FusionAuditSink;
import com.rag.rag.retrieve.strategy.FusionMetrics;
import com.rag.rag.retrieve.strategy.LinearWeightFusionStrategy;
import com.rag.rag.retrieve.strategy.RawScoreFusionStrategy;
import com.rag.rag.retrieve.strategy.RetrievalFusionChangeListener;
import com.rag.rag.retrieve.strategy.RetrievalFusionSettings;
import com.rag.rag.retrieve.strategy.RetrievalFusionStrategy;
import com.rag.rag.retrieve.strategy.RetrievalFusionStrategyFactory;
import com.rag.rag.retrieve.strategy.RrfFusionStrategy;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.util.List;

/**
 * ============================================================================
 * 融合策略装配 RetrievalFusionConfiguration（P21）
 * ----------------------------------------------------------------------------
 * 装配顺序：参数读取器 → 三个内置 SPI → 指标 → 工厂（注册中心/降级/签名）→ 变更监听。
 *
 * Bean 命名注意：三个策略实现的 **Bean 名不能与 P8 的 @Component 重名**
 * （`rrfFusionStrategy` / `weightedFusionStrategy` 已被占用），故统一使用
 * `rrfFusionSpi` / `linearWeightFusionSpi` / `rawScoreFusionSpi`；且它们实现的接口是
 * `RetrievalFusionStrategy`（新 SPI），按类型注入不会与基线 `FusionStrategy` 混淆。
 *
 * 总开关 `rag.retrieval.fusion.enabled=false` 时不装配任何 Bean：
 * HybridRetriever 的 setter 为 optional 注入，自动回到 P8 基线逻辑（需重启生效）。
 * ============================================================================
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RetrievalFusionProperties.class)
@ConditionalOnProperty(name = "rag.retrieval.fusion.enabled", havingValue = "true", matchIfMissing = true)
public class RetrievalFusionConfiguration {

    /** 参数读取器（每请求直读 Environment，天然热刷新）。 */
    @Bean
    public RetrievalFusionSettings retrievalFusionSettings(Environment environment,
                                                           RetrievalFusionProperties properties) {
        return new RetrievalFusionSettings(environment, properties);
    }

    /** RRF 策略（基线语义，k 热配置）。 */
    @Bean
    public RetrievalFusionStrategy rrfFusionSpi() {
        return new RrfFusionStrategy();
    }

    /** 线性加权策略（min-max 归一化后可关闭归一化）。 */
    @Bean
    public RetrievalFusionStrategy linearWeightFusionSpi() {
        return new LinearWeightFusionStrategy();
    }

    /** 原始分策略（不归一化/不做 RRF）。 */
    @Bean
    public RetrievalFusionStrategy rawScoreFusionSpi() {
        return new RawScoreFusionStrategy();
    }

    /** 指标（无 MeterRegistry 时 no-op）。 */
    @Bean
    public FusionMetrics fusionMetrics(ObjectProvider<MeterRegistry> registryProvider,
                                       RetrievalFusionProperties properties) {
        return new FusionMetrics(registryProvider, properties.isMetricsEnabled());
    }

    /** 策略工厂 = 注册中心 + 降级兜底 + 缓存签名提供者。 */
    @Bean
    public RetrievalFusionStrategyFactory retrievalFusionStrategyFactory(
            List<RetrievalFusionStrategy> strategies,
            RetrievalFusionSettings retrievalFusionSettings,
            FusionMetrics fusionMetrics) {
        return new RetrievalFusionStrategyFactory(strategies, retrievalFusionSettings, fusionMetrics);
    }

    /** 配置变更监听（策略切换/参数变更 → 日志 + 审计）。 */
    @Bean
    public RetrievalFusionChangeListener retrievalFusionChangeListener(
            RetrievalFusionSettings retrievalFusionSettings,
            ObjectProvider<FusionAuditSink> auditSink) {
        return new RetrievalFusionChangeListener(retrievalFusionSettings, auditSink);
    }
}
