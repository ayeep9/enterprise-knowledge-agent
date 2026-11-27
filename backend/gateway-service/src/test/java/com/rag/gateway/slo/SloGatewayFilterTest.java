package com.rag.gateway.slo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.common.tenant.TenantContext;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * SLO 网关过滤器单测（P31 门禁①③④）：路径/开关跳过、QPS 预检 429、维度记账、P95 违规标记与响应头。
 */
@SuppressWarnings("unchecked")
class SloGatewayFilterTest {

    private SloProperties properties;

    private SloPriorityService priorityService;

    private SloWindowStats windowStats;

    private SlowQuerySampler sampler;

    private MeterRegistry registry;

    private SloGatewayFilter filter;

    @BeforeEach
    void setUp() {
        properties = new SloProperties();
        priorityService = mock(SloPriorityService.class);
        when(priorityService.resolve(any())).thenReturn(2);
        windowStats = new SloWindowStats(properties);
        sampler = mock(SlowQuerySampler.class);
        registry = new SimpleMeterRegistry();
        ObjectProvider<MeterRegistry> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(registry);
        filter = new SloGatewayFilter(properties, new SloRuleEvaluator(properties), priorityService, windowStats,
                new SloMetrics(provider), sampler, new ObjectMapper());
        TenantContext.clear();
    }

    @Test
    @DisplayName("非 /api 与 /api/slo 自身不参与 SLO 统计；开关关闭全量跳过")
    void shouldNotFilterPaths() {
        assertThat(filter.shouldNotFilter(request("/actuator/health"))).isTrue();
        assertThat(filter.shouldNotFilter(request("/api/slo/overview"))).isTrue();
        assertThat(filter.shouldNotFilter(request("/api/chat"))).isFalse();
        properties.setEnabled(false);
        assertThat(filter.shouldNotFilter(request("/api/chat"))).isTrue();
    }

    @Test
    @DisplayName("租户 QPS 超限：HTTP 429 + code 1013，且不打到业务链")
    void qpsExceeded() throws Exception {
        properties.getDefaults().setQps(1);
        MockFilterChain chain = new MockFilterChain();

        MockHttpServletRequest first = request("/api/chat");
        MockHttpServletResponse firstResponse = new MockHttpServletResponse();
        filter.doFilter(first, firstResponse, chain);

        MockHttpServletRequest second = request("/api/chat");
        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        MockFilterChain secondChain = new MockFilterChain();
        filter.doFilter(second, secondResponse, secondChain);

        assertThat(secondResponse.getStatus()).isEqualTo(429);
        assertThat(secondResponse.getContentAsString()).contains("code").contains("1013");
        assertThat(secondResponse.getHeader("X-Slo-Breach")).isEqualTo("QPS");
        assertThat(secondChain.getRequest()).isNull();
        assertThat(registry.get("rag.slo.breach").tag("reason", "QPS").counter().count()).isEqualTo(1d);
        verify(sampler, never()).sample(any(), any(), anyLong(), any(Integer.class), any());
    }

    @Test
    @DisplayName("放行请求按租户维度记账并回写优先级响应头；kb 维度同时统计")
    void recordsTenantAndKb() throws Exception {
        MockHttpServletRequest request = request("/api/chat");
        request.addHeader("X-Kb-Id", "kb-1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("X-Slo-Priority")).isEqualTo("2");
        assertThat(windowStats.stat("tenant", TenantContext.currentTenant()).samples()).isEqualTo(1L);
        assertThat(windowStats.stat("kb", "kb-1").samples()).isEqualTo(1L);
        SloRequestContext ctx = (SloRequestContext) request.getAttribute(SloRequestContext.ATTR);
        assertThat(ctx.getKbId()).isEqualTo("kb-1");
        assertThat(registry.get("rag.slo.request.duration").tag("tenant_id", TenantContext.currentTenant())
                .tag("kb_id", "kb-1").tag("priority", "2").timer().count()).isEqualTo(1L);
    }

    @Test
    @DisplayName("窗口 P95 超阈值：标记 SLO_BREACH 并写 X-Slo-Breach 响应头")
    void p95BreachHeader() throws Exception {
        String tenant = TenantContext.currentTenant();
        for (int i = 0; i < 10; i++) {
            windowStats.record("tenant", tenant, 5000, true, true);
        }
        MockHttpServletRequest request = request("/api/chat");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        assertThat(response.getHeader("X-Slo-Breach")).contains("P95").contains("SLOW_RATIO");
        assertThat(registry.get("rag.slo.breach").tag("dim_type", "tenant").tag("reason", "P95")
                .counter().count()).isEqualTo(1d);
    }

    private static MockHttpServletRequest request(String uri) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", uri);
        request.setRequestURI(uri);
        return request;
    }
}
