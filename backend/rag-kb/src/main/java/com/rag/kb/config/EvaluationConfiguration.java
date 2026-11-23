package com.rag.kb.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.kb.evaluation.audit.EvaluationAuditPublisher;
import com.rag.kb.evaluation.audit.EvaluationAuditSink;
import com.rag.kb.evaluation.sample.RetrievalSampleAspect;
import com.rag.kb.evaluation.sample.RetrievalSampleSampler;
import com.rag.kb.evaluation.sample.SampleDeduper;
import com.rag.kb.evaluation.sample.SamplePayloadBuilder;
import com.rag.kb.evaluation.sample.SamplePersister;
import com.rag.kb.evaluation.sample.SampleQueueDispatcher;
import com.rag.kb.metric.EvaluationMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ============================================================================
 * 评估装配 EvaluationConfiguration（P23 交付物 1/4）
 * ----------------------------------------------------------------------------
 * 全部 Bean 无条件装配（与 P20/P21/P22 一致）：采样开关是运行期判定，保证
 * Nacos 关闭→开启无需重启（门禁⑥）。
 *
 * 注意：SampleQueueDispatcher 后备队列按 MAX_QUEUE_CAPACITY 分配，实际生效积压上限
 * 每次提交时从 EvaluationProperties 实时读取，因此 queue-size 也可 Nacos 热调整。
 * ============================================================================
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(EvaluationProperties.class)
public class EvaluationConfiguration {

    /** 指标（无 MeterRegistry 时 no-op）。 */
    @Bean
    @ConditionalOnMissingBean
    public EvaluationMetrics evaluationMetrics(ObjectProvider<MeterRegistry> registry,
                                               EvaluationProperties properties) {
        return new EvaluationMetrics(registry, properties.isMetricsEnabled());
    }

    /** 去重器。 */
    @Bean
    @ConditionalOnMissingBean
    public SampleDeduper sampleDeduper() {
        return new SampleDeduper();
    }

    /** 载荷构建器。 */
    @Bean
    @ConditionalOnMissingBean
    public SamplePayloadBuilder samplePayloadBuilder(ObjectProvider<ObjectMapper> objectMapper) {
        return new SamplePayloadBuilder(objectMapper == null ? null : objectMapper.getIfAvailable());
    }

    /** 落库器。 */
    @Bean
    @ConditionalOnMissingBean
    public SamplePersister samplePersister(ObjectProvider<EvaluationProperties> properties,
                                           com.rag.kb.repository.RetrievalSampleRepository repository,
                                           EvaluationMetrics metrics) {
        return new SamplePersister(properties, repository, metrics);
    }

    /** 有界队列派发器。 */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public SampleQueueDispatcher sampleQueueDispatcher(ObjectProvider<EvaluationProperties> properties,
                                                       SamplePersister persister,
                                                       EvaluationMetrics metrics) {
        return new SampleQueueDispatcher(persister, metrics,
                () -> properties.getIfAvailable(EvaluationProperties::new).effectiveQueueSize());
    }

    /** 采样器。 */
    @Bean
    @ConditionalOnMissingBean
    public RetrievalSampleSampler retrievalSampleSampler(
            ObjectProvider<EvaluationProperties> properties,
            SampleQueueDispatcher dispatcher,
            SamplePayloadBuilder payloadBuilder,
            SampleDeduper deduper,
            EvaluationMetrics metrics,
            ObjectProvider<com.rag.common.repository.DocumentRepository> documentRepository,
            ObjectProvider<com.rag.rag.retrieve.strategy.FusionSignatureProvider> fusionSignatureProvider) {
        return new RetrievalSampleSampler(properties, dispatcher, payloadBuilder, deduper, metrics,
                documentRepository, fusionSignatureProvider);
    }

    /** 采样切面（@Aspect 只允许 @Bean 装配，避免双代理）。 */
    @Bean
    @ConditionalOnMissingBean
    public RetrievalSampleAspect retrievalSampleAspect(RetrievalSampleSampler sampler) {
        return new RetrievalSampleAspect(sampler);
    }

    /** 审计实现（ObjectProvider 在 EvaluationAuditPublisher 内部，缺失时 no-op）。 */
    @Bean
    @ConditionalOnMissingBean(EvaluationAuditSink.class)
    public EvaluationAuditPublisher evaluationAuditPublisher(
            ObjectProvider<com.rag.agent.toolkit.audit.ToolAuditService> auditService) {
        return new EvaluationAuditPublisher(auditService);
    }
}
