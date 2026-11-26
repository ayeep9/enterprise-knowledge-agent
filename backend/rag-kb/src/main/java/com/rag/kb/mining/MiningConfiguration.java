package com.rag.kb.mining;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.agent.toolkit.audit.ToolAuditService;
import com.rag.kb.repository.AnnotationScoreRepository;
import com.rag.kb.repository.ReindexTaskRepository;
import com.rag.kb.repository.RetrievalSampleRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;

/**
 * 挖掘装配 MiningConfiguration（P29）：全部 Bean 无条件装配，开关运行期判定，
 * 保证 Nacos 关闭→开启无需重启（门禁⑥）；后台任务固定单线程，避免并发重复触发。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(MiningProperties.class)
public class MiningConfiguration {

    /** JSON 兜底（无 ObjectMapper Bean 时自建，仅离线任务使用）。 */
    @Bean
    @ConditionalOnMissingBean
    public RetrievalSampleCleaner retrievalSampleCleaner(ObjectProvider<ObjectMapper> mapper,
                                                         MiningProperties properties) {
        return new RetrievalSampleCleaner(mapper(), properties);
    }

    /** 难例分级器。 */
    @Bean
    @ConditionalOnMissingBean
    public HardCaseMiner hardCaseMiner(ObjectProvider<ObjectMapper> mapper, MiningProperties properties) {
        return new HardCaseMiner(mapper(), properties);
    }

    /** 数据集导出。 */
    @Bean
    @ConditionalOnMissingBean
    public DatasetExporter datasetExporter(ObjectProvider<ObjectMapper> mapper, MiningProperties properties,
                                           RetrievalSampleRepository repository) {
        return new DatasetExporter(mapper(), properties, repository);
    }

    /** 指标。 */
    @Bean
    @ConditionalOnMissingBean
    public MiningMetrics miningMetrics(ObjectProvider<MeterRegistry> registry, MiningProperties properties) {
        return new MiningMetrics(registry, properties.isMetricsEnabled());
    }

    /** 审计（ToolAuditService 缺失时 no-op）。 */
    @Bean
    @ConditionalOnMissingBean(MiningAuditSink.class)
    public MiningAuditPublisher miningAuditPublisher(ObjectProvider<ToolAuditService> auditService,
                                                     MiningProperties properties) {
        return new MiningAuditPublisher(auditService, properties.isAuditEnabled());
    }

    /** 增量重索引触发器。 */
    @Bean
    @ConditionalOnMissingBean
    public ReindexTrigger reindexTrigger(MiningProperties properties, ReindexTaskRepository taskRepository,
                                         RetrievalSampleRepository sampleRepository,
                                         com.rag.common.repository.DocumentRepository documentRepository,
                                         ObjectProvider<com.rag.rag.doc.DocService> docService,
                                         ObjectProvider<com.rag.kb.diagnose.AlarmTicketService> alarmService,
                                         MiningMetrics metrics, MiningAuditSink audit,
                                         @org.springframework.beans.factory.annotation.Qualifier("miningExecutor")
                                         Executor miningExecutor) {
        return new ReindexTrigger(properties, taskRepository, sampleRepository, documentRepository,
                docService, alarmService, metrics, audit, miningExecutor);
    }

    /** 挖掘编排 + 定时调度。 */
    @Bean
    @ConditionalOnMissingBean
    public MiningService miningService(MiningProperties properties, RetrievalSampleRepository sampleRepository,
                                       com.rag.kb.repository.AnnotationScoreRepository scoreRepository,
                                       RetrievalSampleCleaner cleaner, HardCaseMiner miner,
                                       DatasetExporter exporter, ReindexTrigger reindexTrigger,
                                       MiningMetrics metrics, MiningAuditSink audit,
                                       @org.springframework.beans.factory.annotation.Qualifier("miningExecutor")
                                       Executor miningExecutor) {
        return new MiningService(properties, sampleRepository, scoreRepository, cleaner, miner, exporter,
                reindexTrigger, metrics, audit, miningExecutor);
    }

    /** 挖掘/重索引后台线程池（单线程串行，防止同空间并发重建）。 */
    @Bean(name = "miningExecutor")
    @ConditionalOnMissingBean(name = "miningExecutor")
    public Executor miningExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("mining-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(10);
        executor.initialize();
        return executor;
    }

    private static ObjectMapper mapper() {
        return new ObjectMapper();
    }
}
