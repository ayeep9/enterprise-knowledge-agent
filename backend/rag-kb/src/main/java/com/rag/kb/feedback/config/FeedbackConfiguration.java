package com.rag.kb.feedback.config;

import com.rag.kb.feedback.FeedbackDeduper;
import com.rag.kb.feedback.FeedbackMetrics;
import com.rag.kb.feedback.FeedbackQueueDispatcher;
import com.rag.kb.feedback.FeedbackReflowWriter;
import com.rag.kb.feedback.UserFeedbackService;
import com.rag.kb.feedback.audit.FeedbackAuditSink;
import com.rag.kb.repository.RetrievalSampleRepository;
import com.rag.kb.space.rbac.KbRbacService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.agent.toolkit.session.SessionManager;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ============================================================================
 * 反馈链路装配 FeedbackConfiguration（P24 交付物 3）
 * ----------------------------------------------------------------------------
 * 所有 Bean 走 @Bean 显式装配，便于单测直接 new；配置类仅注册属性。
 * 注意：@ConfigurationPropertiesScan 不覆盖本包，必须 @EnableConfigurationProperties。
 * ============================================================================
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(FeedbackProperties.class)
public class FeedbackConfiguration {

    /** 指标。 */
    @Bean
    public FeedbackMetrics feedbackMetrics(ObjectProvider<MeterRegistry> registryProvider,
                                           FeedbackProperties properties) {
        return new FeedbackMetrics(registryProvider, properties.isMetricsEnabled());
    }

    /** 去重器。 */
    @Bean
    public FeedbackDeduper feedbackDeduper() {
        return new FeedbackDeduper();
    }

    /** 回流写端。 */
    @Bean
    public FeedbackReflowWriter feedbackReflowWriter(ObjectProvider<FeedbackProperties> propertiesProvider,
                                                     RetrievalSampleRepository sampleRepository,
                                                     ObjectProvider<ObjectMapper> objectMapper,
                                                     FeedbackMetrics metrics,
                                                     ObjectProvider<FeedbackAuditSink> auditProvider) {
        return new FeedbackReflowWriter(propertiesProvider, sampleRepository, objectMapper, metrics,
                auditProvider);
    }

    /** 异步派发器（destroyMethod=close 关闭单线程池）。 */
    @Bean(destroyMethod = "close")
    public FeedbackQueueDispatcher feedbackQueueDispatcher(
            ObjectProvider<FeedbackProperties> propertiesProvider, FeedbackReflowWriter writer,
            FeedbackMetrics metrics, ObjectProvider<FeedbackAuditSink> auditProvider) {
        return new FeedbackQueueDispatcher(propertiesProvider, writer, metrics, auditProvider);
    }

    /** 反馈服务。 */
    @Bean
    public UserFeedbackService userFeedbackService(ObjectProvider<FeedbackProperties> propertiesProvider,
                                                  FeedbackQueueDispatcher dispatcher,
                                                  FeedbackDeduper deduper, FeedbackMetrics metrics,
                                                  ObjectProvider<FeedbackAuditSink> auditProvider,
                                                  KbRbacService rbac,
                                                  RetrievalSampleRepository sampleRepository,
                                                  ObjectProvider<SessionManager> sessionProvider) {
        return new UserFeedbackService(propertiesProvider, dispatcher, deduper, metrics, auditProvider,
                rbac, sampleRepository, sessionProvider);
    }
}
