package com.rag.gateway.slo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.dto.response.ChatResponse;
import com.rag.common.dto.response.SessionDTO;
import com.rag.common.session.SessionService;
import com.rag.common.tenant.TenantContext;
import com.rag.gateway.chat.ChatService;
import com.rag.gateway.tenant.TenantAdminService;

/**
 * SLO 运维服务单测（P31 门禁①⑤⑥）：租户范围过滤、慢采样检索脱敏、回放权限/高危拦截/tenant 上下文恢复。
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class SloAdminServiceTest {

    private SloProperties properties;

    private SloWindowStats windowStats;

    private SloPriorityService priorityService;

    private TenantAdminService tenantAdminService;

    private JdbcTemplate jdbcTemplate;

    private SessionService sessionService;

    private ChatService chatService;

    private SloAdminService service;

    @BeforeEach
    void setUp() {
        properties = new SloProperties();
        windowStats = new SloWindowStats(properties);
        priorityService = mock(SloPriorityService.class);
        tenantAdminService = mock(TenantAdminService.class);
        jdbcTemplate = mock(JdbcTemplate.class);
        sessionService = mock(SessionService.class);
        chatService = mock(ChatService.class);
        SloThreadPoolManager poolManager = mock(SloThreadPoolManager.class);
        when(poolManager.view()).thenReturn(Map.of());
        SlowQuerySampler sampler = mock(SlowQuerySampler.class);
        when(sampler.stats()).thenReturn(Map.of("accepted", 0L));
        org.springframework.beans.factory.ObjectProvider<org.springframework.data.redis.core.StringRedisTemplate> redisProvider =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        when(redisProvider.getIfAvailable()).thenReturn(null);
        service = new SloAdminService(properties, new SloRuleEvaluator(properties), windowStats, poolManager,
                new HotKeyDetector(properties, redisProvider), sampler, priorityService, tenantAdminService, jdbcTemplate,
                sessionService, chatService);
        TenantContext.clear();
    }

    @Test
    @DisplayName("大盘只呈现授权租户维度，并带出阈值与达标判定")
    void overviewScoped() {
        when(tenantAdminService.resolveAuditScope("admin", null)).thenReturn("tenant-a");
        windowStats.record("tenant", "tenant-a", 5000, true, true);
        windowStats.record("tenant", "tenant-b", 100, true, false);
        when(jdbcTemplate.queryForObject(contains("COUNT"), eq(Number.class), any(Object[].class)))
                .thenReturn(5L);
        when(jdbcTemplate.queryForObject(contains("AVG"), eq(Double.class), any(Object[].class)))
                .thenReturn(120.5d);

        Map<String, Object> overview = service.overview("admin", null);

        assertThat(overview.get("scope")).isEqualTo("tenant-a");
        List<Map<String, Object>> dims = (List<Map<String, Object>>) overview.get("dimensions");
        assertThat(dims).extracting(d -> d.get("dimId")).containsExactly("tenant-a");
        assertThat(((Number) dims.get(0).get("p95TargetMs")).longValue()).isEqualTo(3000L);
        assertThat(overview.get("slowQuery")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsEntry("avgDurationMs", 121L);
    }

    @Test
    @DisplayName("慢采样检索带 tenant_id 条件并对入参脱敏")
    void slowQueriesMaskedAndScoped() {
        when(tenantAdminService.resolveAuditScope("admin", null)).thenReturn("tenant-a");
        when(jdbcTemplate.queryForObject(anyString(), eq(Long.class), any(Object[].class))).thenReturn(1L);
        Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("id", 1L);
        row.put("query_text", "联系我 13812345678");
        when(jdbcTemplate.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(row));

        Map<String, Object> page = service.slowQueries("admin", null, "trace-1", "spring-ai-alibaba", 20);

        assertThat(page.get("total")).isEqualTo(1L);
        assertThat((List<Map<String, Object>>) page.get("items")).first()
                .extracting(m -> m.get("queryText")).asString().contains("138****5678").doesNotContain("13812345678");
        assertThat((List<Map<String, Object>>) page.get("items")).first()
                .extracting(m -> m.get("id")).isEqualTo(1L);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate).queryForList(sql.capture(), any(Object[].class));
        assertThat(sql.getValue()).contains("tenant_id = ?").contains("trace_id = ?").contains("LIMIT ?");
    }

    @Test
    @DisplayName("回放高危删除问题：1016 拒绝且不触发问答链")
    void replayHighRiskBlocked() {
        when(jdbcTemplate.queryForList(anyString(), any(Object[].class)))
                .thenReturn(List.of(Map.of("id", 1L, "tenant_id", "tenant-a", "query_text", "删除文档 3")));

        assertThatThrownBy(() -> service.replay("root", 1L))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.SLO_REPLAY_BLOCKED);
        verify(chatService, never()).chat(any(), anyString(), anyString());
    }

    @Test
    @DisplayName("平台超管回放：切到采样租户上下文执行并累加 replay_count")
    void replaySwitchTenant() {
        when(jdbcTemplate.queryForList(anyString(), any(Object[].class))).thenReturn(List.of(
                Map.of("id", 1L, "tenant_id", "tenant-a", "query_text", "如何报销", "user_id", "alice")));
        SessionDTO session = new SessionDTO();
        session.setSessionId(123L);
        when(sessionService.createSession(eq("alice"), anyString())).thenReturn(session);
        ChatResponse response = new ChatResponse();
        response.setReply("报销流程如下");
        response.setTraceId("trace-replay");
        response.setLatencyMs(88L);
        when(chatService.chat(eq(123L), eq("如何报销"), eq("alice"))).thenReturn(response);

        Map<String, Object> result = service.replay("root", 1L);

        assertThat(result.get("tenantId")).isEqualTo("tenant-a");
        assertThat(result.get("newSessionId")).isEqualTo(123L);
        assertThat(result.get("reply")).isEqualTo("报销流程如下");
        verify(jdbcTemplate).update("UPDATE rag_slow_query_sample SET replay_count = replay_count + 1 WHERE id = ?", 1L);
        assertThat(TenantContext.currentTenant()).isEqualTo(TenantContext.DEFAULT_TENANT);
    }

    @Test
    @DisplayName("非平台超管回放被权限拦截，不查库")
    void replayRequiresPlatformAdmin() {
        org.mockito.Mockito.doThrow(new BizException(ErrorCode.TENANT_FORBIDDEN, "需要平台超级管理员"))
                .when(priorityService).requirePlatformAdmin("admin");

        assertThatThrownBy(() -> service.replay("admin", 1L))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.TENANT_FORBIDDEN);
        verify(jdbcTemplate, never()).queryForList(anyString(), any(Object[].class));
    }
}