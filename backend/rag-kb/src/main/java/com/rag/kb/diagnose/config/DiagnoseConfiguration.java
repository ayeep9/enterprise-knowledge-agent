package com.rag.kb.diagnose.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.agent.toolkit.audit.ToolAuditRepository;
import com.rag.agent.toolkit.audit.ToolAuditService;
import com.rag.common.lock.LockService;
import com.rag.kb.diagnose.AlarmTicketService;
import com.rag.kb.diagnose.DiagnosisEngine;
import com.rag.kb.diagnose.DiagnosisScheduler;
import com.rag.kb.diagnose.audit.AlarmAuditPublisher;
import com.rag.kb.diagnose.metric.DiagnoseMetrics;
import com.rag.kb.diagnose.push.AlarmChannel;
import com.rag.kb.diagnose.push.AlarmPushService;
import com.rag.kb.diagnose.push.LogAlarmChannel;
import com.rag.kb.diagnose.push.WebhookAlarmChannel;
import com.rag.kb.diagnose.rule.DiagnosisRule;
import com.rag.kb.diagnose.rule.MetricAggregator;
import com.rag.kb.diagnose.rule.impl.FeedbackRules;
import com.rag.kb.diagnose.rule.impl.PerformanceRules;
import com.rag.kb.diagnose.rule.impl.RecallRules;
import com.rag.kb.diagnose.rule.impl.StrategyRules;
import com.rag.kb.diagnose.rule.impl.ToolCallRule;
import com.rag.kb.repository.AlarmTicketRepository;
import com.rag.kb.space.rbac.KbRbacService;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/**
 * ============================================================================
 * 诊断模块装配 DiagnoseConfiguration（P25）
 * ----------------------------------------------------------------------------
 * 1. @EnableConfigurationProperties：gateway 的 @ConfigurationPropertiesScan 只覆盖
 *    com.rag.kb.config，diagnose.config 子包需显式启用（与 P23 同坑）；
 * 2. 规则以 @Bean 注册（List<DiagnosisRule> 注入引擎），新增规则只加一个 Bean；
 * 3. 推送渠道以 @Bean 注册（List<AlarmChannel> 注入门面）；
 * 4. 所有 Bean 均 @ConditionalOnMissingBean 语义由「只在网关/本模块装配」保证，
 *    单测可直接 new 构造，不依赖 Spring 容器。
 * ============================================================================
 */
@Configuration
@EnableConfigurationProperties({DiagnoseProperties.class, AlarmPushProperties.class})
public class DiagnoseConfiguration {

    /** 指标（无 MeterRegistry 时 no-op）。 */
    @Bean
    public DiagnoseMetrics diagnoseMetrics(ObjectProvider<MeterRegistry> registries,
                                           DiagnoseProperties properties) {
        return new DiagnoseMetrics(registries, properties.isMetricsEnabled());
    }

    /** 审计（tool_name=kb-alarm）。 */
    @Bean
    public AlarmAuditPublisher alarmAuditPublisher(ObjectProvider<ToolAuditService> auditService,
                                                   DiagnoseProperties properties) {
        return new AlarmAuditPublisher(auditService, properties.isAuditEnabled());
    }

    /** 召回质量规则。 */
    @Bean
    public DiagnosisRule recallRules() {
        return new RecallRules();
    }

    /** 反馈/精度规则。 */
    @Bean
    public DiagnosisRule feedbackRules() {
        return new FeedbackRules();
    }

    /** 性能规则。 */
    @Bean
    public DiagnosisRule performanceRules() {
        return new PerformanceRules();
    }

    /** 索引/策略分化规则。 */
    @Bean
    public DiagnosisRule strategyRules() {
        return new StrategyRules();
    }

    /** 工具调用异常规则。 */
    @Bean
    public DiagnosisRule toolCallRule() {
        return new ToolCallRule();
    }

    /** 日志推送渠道。 */
    @Bean
    public AlarmChannel logAlarmChannel() {
        return new LogAlarmChannel();
    }

    /** Webhook 推送渠道（预留对接 IM）。 */
    @Bean
    public AlarmChannel webhookAlarmChannel(ObjectProvider<ObjectMapper> objectMapper) {
        return new WebhookAlarmChannel(objectMapper.getIfAvailable(ObjectMapper::new));
    }

    /** 推送门面。 */
    @Bean
    public AlarmPushService alarmPushService(AlarmPushProperties pushProperties,
                                             List<AlarmChannel> channels,
                                             AlarmAuditPublisher audit,
                                             DiagnoseMetrics metrics) {
        return new AlarmPushService(pushProperties, channels, audit, metrics);
    }

    /** 工单服务。 */
    @Bean
    public AlarmTicketService alarmTicketService(AlarmTicketRepository repository, KbRbacService rbac,
                                                 AlarmPushService pushService, AlarmAuditPublisher audit,
                                                 DiagnoseMetrics metrics, DiagnoseProperties properties,
                                                 AlarmPushProperties pushProperties,
                                                 ObjectProvider<ObjectMapper> objectMapper) {
        return new AlarmTicketService(repository, rbac, pushService, audit, metrics, properties,
                pushProperties, objectMapper.getIfAvailable(ObjectMapper::new));
    }

    /** 诊断引擎。 */
    @Bean
    public DiagnosisEngine diagnosisEngine(MetricAggregator aggregator, List<DiagnosisRule> rules,
                                           AlarmTicketService ticketService, AlarmAuditPublisher audit,
                                           DiagnoseMetrics metrics, DiagnoseProperties properties,
                                           LockService lockService, ToolAuditRepository toolAuditRepository) {
        return new DiagnosisEngine(aggregator, rules, ticketService, audit, metrics, properties,
                lockService, toolAuditRepository);
    }

    /** 诊断调度器。 */
    @Bean
    public DiagnosisScheduler diagnosisScheduler(DiagnosisEngine engine, DiagnoseProperties properties) {
        return new DiagnosisScheduler(engine, properties);
    }
}
