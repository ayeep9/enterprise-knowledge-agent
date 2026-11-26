package com.rag.agent.modelpool;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P28 门禁⑤：路由链路标签单测（MDC 写入/清理 + 路由指标 + 备用解析）。
 */
class ModelRouteInterceptorTest {

    private static final String SA = "spring-ai-alibaba";

    @AfterEach
    void cleanup() {
        MDC.clear();
    }

    @Test
    void beginWritesMdcLabelsAndRouteMetric() {
        ModelRouteService service = mock(ModelRouteService.class);
        ModelRouteMetrics metrics = mock(ModelRouteMetrics.class);
        ModelCircuitBreaker breaker = mock(ModelCircuitBreaker.class);
        ModelPoolProperties.ModelEndpoint ep = new ModelPoolProperties.ModelEndpoint();
        ep.setId("main");
        ep.setProvider("ollama");
        RouteDecision d = new RouteDecision(SA, "main", "ollama", ep,
                ModelRouteService.STATUS_OK, "权重分流", true);
        when(service.decide(SA)).thenReturn(d);

        ModelRouteInterceptor interceptor = new ModelRouteInterceptor(service, metrics, breaker);
        RouteDecision got = interceptor.begin(SA);
        assertEquals(d, got);
        assertEquals("main", MDC.get(ModelRouteInterceptor.MDC_MODEL_ID));
        assertEquals("ollama", MDC.get(ModelRouteInterceptor.MDC_MODEL_PROVIDER));
        assertEquals("ok", MDC.get(ModelRouteInterceptor.MDC_ROUTE_STATUS));
        verify(metrics).registerCircuitGauge(SA, "main", breaker);
        verify(metrics).recordRoute(SA, "main", "ollama", ModelRouteService.STATUS_OK);

        interceptor.clear();
        assertNull(MDC.get(ModelRouteInterceptor.MDC_MODEL_ID));
        assertNull(MDC.get(ModelRouteInterceptor.MDC_ROUTE_STATUS));
    }

    @Test
    void passthroughKeepsModelLabelEmpty() {
        ModelRouteService service = mock(ModelRouteService.class);
        ModelRouteMetrics metrics = mock(ModelRouteMetrics.class);
        ModelCircuitBreaker breaker = mock(ModelCircuitBreaker.class);
        when(service.decide(SA)).thenReturn(RouteDecision.passthrough(SA,
                ModelRouteService.STATUS_DISABLED, "路由开关关闭"));
        ModelRouteInterceptor interceptor = new ModelRouteInterceptor(service, metrics, breaker);
        interceptor.begin(SA);
        assertNull(MDC.get(ModelRouteInterceptor.MDC_MODEL_ID));
        assertEquals("disabled", MDC.get(ModelRouteInterceptor.MDC_ROUTE_STATUS));
        verify(metrics).recordRoute(SA, null, null, ModelRouteService.STATUS_DISABLED);
    }

    @Test
    void fallbackAppliesLabelsWhenAvailable() {
        ModelRouteService service = mock(ModelRouteService.class);
        ModelRouteMetrics metrics = mock(ModelRouteMetrics.class);
        ModelCircuitBreaker breaker = mock(ModelCircuitBreaker.class);
        ModelPoolProperties.ModelEndpoint ep = new ModelPoolProperties.ModelEndpoint();
        ep.setId("backup");
        ep.setProvider("ollama");
        when(service.decideFallback(anyString(), anyString())).thenReturn(
                new RouteDecision(SA, "backup", "ollama", ep,
                        ModelRouteService.STATUS_FALLBACK, "主模型失败，自动切备用", true));
        ModelRouteInterceptor interceptor = new ModelRouteInterceptor(service, metrics, breaker);
        RouteDecision d = interceptor.fallback(SA, "main");
        assertEquals("backup", d.modelId());
        assertEquals("backup", MDC.get(ModelRouteInterceptor.MDC_MODEL_ID));
        assertEquals("fallback", MDC.get(ModelRouteInterceptor.MDC_ROUTE_STATUS));
    }

    @Test
    void fallbackNoCandidateLeavesLabelsUntouched() {
        ModelRouteService service = mock(ModelRouteService.class);
        ModelRouteMetrics metrics = mock(ModelRouteMetrics.class);
        ModelCircuitBreaker breaker = mock(ModelCircuitBreaker.class);
        when(service.decideFallback(anyString(), anyString())).thenReturn(null);
        ModelRouteInterceptor interceptor = new ModelRouteInterceptor(service, metrics, breaker);
        assertNull(interceptor.fallback(SA, "main"));
    }
}
