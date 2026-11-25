package com.rag.gateway.obs;

import com.rag.agent.metrics.AgentMetricsService;
import com.rag.agent.metrics.AgentMetricsSettings;
import com.rag.kb.diagnose.AlarmTicketService;
import com.rag.kb.diagnose.rule.MetricSnapshot;
import com.rag.kb.diagnose.rule.RootCauseType;
import com.rag.kb.diagnose.rule.RuleFinding;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ============================================================================
 * AgentMetricsAlertEvaluator 单测（P27 门禁⑥ 告警联动 P25）
 * ----------------------------------------------------------------------------
 * 覆盖：
 *   1. 错误率超阈值 → 以 AGENT_ENGINE_ERROR_RATE + UNKNOWN 根因 + __global__ 开单；
 *   2. 冷却窗口内的第二轮评估不重复开单；
 *   3. 指标开关/告警开关关闭时完全不触发。
 * ============================================================================
 */
class AgentMetricsAlertEvaluatorTest {

    private AgentMetricsService metrics;

    private AgentMetricsSettings settings;

    private AlarmTicketService ticketService;

    private AgentMetricsAlertEvaluator evaluator;

    @BeforeEach
    void setUp() {
        metrics = mock(AgentMetricsService.class);
        settings = mock(AgentMetricsSettings.class);
        ticketService = mock(AlarmTicketService.class);
        when(settings.enabled()).thenReturn(true);
        when(settings.alertEnabled()).thenReturn(true);
        when(settings.windowSeconds()).thenReturn(300L);
        when(settings.minSamples()).thenReturn(3);
        when(settings.errorRateThreshold()).thenReturn(0.2d);
        when(settings.p95ThresholdMs()).thenReturn(5000L);
        when(settings.alertCooldownSeconds()).thenReturn(300L);
        when(settings.dashboardUrl()).thenReturn("/grafana/d/rag-agent-dual-engine");
        when(ticketService.createOrMerge(any(RuleFinding.class), any(MetricSnapshot.class), anyString()))
                .thenReturn(Map.of("kind", "created", "ticketId", 7L));
        evaluator = new AgentMetricsAlertEvaluator(metrics, settings, provider(ticketService));
    }

    @Test
    @DisplayName("错误率超阈值：开 AGENT_ENGINE_ERROR_RATE 工单，根因 UNKNOWN，归属 __global__")
    void raisesTicketOnErrorRate() {
        when(metrics.windowStats()).thenReturn(stats(0.5d, 800L, 10));

        evaluator.evaluate();

        ArgumentCaptor<RuleFinding> captor = ArgumentCaptor.forClass(RuleFinding.class);
        verify(ticketService).createOrMerge(captor.capture(), any(MetricSnapshot.class), anyString());
        RuleFinding finding = captor.getValue();
        assertThat(finding.ruleName()).isEqualTo(AgentMetricsAlertEvaluator.RULE_ERROR_RATE);
        assertThat(finding.rootCause()).isEqualTo(RootCauseType.UNKNOWN);
        assertThat(finding.kbId()).isEqualTo(RuleFinding.GLOBAL_SCOPE);
        assertThat(finding.currentValue()).isEqualTo(0.5d);
        assertThat(finding.threshold()).isEqualTo(0.2d);
        assertThat(finding.detail()).contains("engine=spring-ai-alibaba").contains("/actuator/prometheus");
    }

    @Test
    @DisplayName("冷却期内重复评估不重复开单")
    void respectsCooldown() {
        when(metrics.windowStats()).thenReturn(stats(0.5d, 800L, 10));

        evaluator.evaluate();
        evaluator.evaluate();

        verify(ticketService, times(1)).createOrMerge(any(RuleFinding.class), any(MetricSnapshot.class), anyString());
    }

    @Test
    @DisplayName("样本不足 min-samples 不触发")
    void skipsWhenNotEnoughSamples() {
        when(metrics.windowStats()).thenReturn(stats(0.9d, 9000L, 2));

        evaluator.evaluate();

        verify(ticketService, never()).createOrMerge(any(RuleFinding.class), any(MetricSnapshot.class), anyString());
    }

    @Test
    @DisplayName("告警开关关闭：即使指标越界也不开单")
    void disabledBySwitch() {
        when(settings.alertEnabled()).thenReturn(false);
        when(metrics.windowStats()).thenReturn(stats(0.5d, 800L, 10));

        evaluator.evaluate();

        verify(ticketService, never()).createOrMerge(any(RuleFinding.class), any(MetricSnapshot.class), anyString());
    }

    @Test
    @DisplayName("P95 超阈值：开 AGENT_P95_LATENCY 工单")
    void raisesTicketOnP95() {
        when(metrics.windowStats()).thenReturn(stats(0.0d, 9000L, 10));

        evaluator.evaluate();

        ArgumentCaptor<RuleFinding> captor = ArgumentCaptor.forClass(RuleFinding.class);
        verify(ticketService).createOrMerge(captor.capture(), any(MetricSnapshot.class), anyString());
        assertThat(captor.getValue().ruleName()).isEqualTo(AgentMetricsAlertEvaluator.RULE_P95_LATENCY);
        assertThat(captor.getValue().currentValue()).isEqualTo(9000d);
    }

    /** 单引擎窗口统计。 */
    private static Map<String, AgentMetricsService.WindowStat> stats(double errorRate, long p95, int samples) {
        Map<String, AgentMetricsService.WindowStat> map = new LinkedHashMap<>();
        map.put("spring-ai-alibaba", new AgentMetricsService.WindowStat("spring-ai-alibaba", samples,
                (int) Math.round(errorRate * samples), errorRate, p95, 500L, 300L));
        return map;
    }

    /** 固定值 ObjectProvider。 */
    private static <T> ObjectProvider<T> provider(T value) {
        return new ObjectProvider<>() {
            @Override
            public T getObject(Object... args) {
                return value;
            }

            @Override
            public T getIfAvailable() {
                return value;
            }

            @Override
            public T getIfUnique() {
                return value;
            }

            @Override
            public T getObject() {
                return value;
            }

            @Override
            public Iterator<T> iterator() {
                return List.of(value).iterator();
            }
        };
    }
}
