package com.rag.rag.retrieve.experiment.config;

import com.rag.common.repository.DocumentRepository;
import com.rag.rag.retrieve.experiment.ExperimentAspect;
import com.rag.rag.retrieve.experiment.ExperimentMetrics;
import com.rag.rag.retrieve.experiment.ExperimentOverrides;
import com.rag.rag.retrieve.experiment.ExperimentValidator;
import com.rag.rag.retrieve.experiment.RetrievalExperimentProperties;
import com.rag.rag.retrieve.experiment.RetrievalExperimentRouter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ============================================================================
 * 实验装配 ExperimentConfiguration（P22 交付物 1/4/6 的 Bean 装配）
 * ----------------------------------------------------------------------------
 * 注意：**不使用 @ConditionalOnProperty**。总开关是运行期判定，这样 Nacos 下发
 * `enabled=false/true` 可以免重启切换（门禁⑤）；如果做成条件装配，关→开必须重启，
 * 与「Nacos 改开关无需重启」冲突。
 *
 * 切面只在这里以 @Bean 装配（不加 @Component），避免双重代理。
 * ============================================================================
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RetrievalExperimentProperties.class)
public class ExperimentConfiguration {

    /** 进程内临时覆盖（在线切量/停用；Nacos 配置仍是持久真源）。 */
    @Bean
    @ConditionalOnMissingBean
    public ExperimentOverrides experimentOverrides() {
        return new ExperimentOverrides();
    }

    /** 配置校验器（含同 kbId 互斥检查）。 */
    @Bean
    @ConditionalOnMissingBean
    public ExperimentValidator experimentValidator(RetrievalExperimentProperties properties) {
        return new ExperimentValidator(properties.getMaxVariants());
    }

    /** 实验指标。 */
    @Bean
    @ConditionalOnMissingBean
    public ExperimentMetrics experimentMetrics(ObjectProvider<MeterRegistry> registryProvider,
                                               RetrievalExperimentProperties properties) {
        return new ExperimentMetrics(registryProvider, properties.isMetricsEnabled());
    }

    /** 流量路由器（同时是缓存实验签名提供者）。 */
    @Bean
    @ConditionalOnMissingBean
    public RetrievalExperimentRouter retrievalExperimentRouter(
            ObjectProvider<RetrievalExperimentProperties> propertiesProvider,
            ObjectProvider<DocumentRepository> documentRepositoryProvider,
            ExperimentOverrides overrides,
            ExperimentValidator validator,
            ExperimentMetrics metrics) {
        return new RetrievalExperimentRouter(propertiesProvider, documentRepositoryProvider,
                overrides, validator, metrics);
    }

    /** 染色切面（唯一装配点）。 */
    @Bean
    @ConditionalOnMissingBean
    public ExperimentAspect experimentAspect(RetrievalExperimentRouter router) {
        return new ExperimentAspect(router);
    }
}
