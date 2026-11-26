package com.rag.gateway.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.tenant.TenantContext;
import com.rag.common.tenant.TenantProperties;
import com.rag.kb.diagnose.AlarmTicketService;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * 租户配额单测（P30 门禁③）：文档/分片/会话/导出/模型额度、超限拦截、P25 工单、Nacos 默认回退。
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class TenantQuotaServiceTest {

    private FakeJdbc jdbc;
    private TenantProperties properties;
    private SimpleMeterRegistry registry;
    private StringRedisTemplate redis;
    private ValueOperations<String, String> ops;
    private AlarmTicketService alarmService;
    private TenantQuotaService service;

    @BeforeEach
    void setUp() {
        jdbc = new FakeJdbc();
        properties = new TenantProperties();
        registry = new SimpleMeterRegistry();
        redis = mock(StringRedisTemplate.class);
        ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        when(ops.increment(anyString())).thenReturn(1L);
        alarmService = mock(AlarmTicketService.class);
        ObjectProvider<AlarmTicketService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(alarmService);
        service = new TenantQuotaService(jdbc, properties, new TenantMetrics(registry), redis, provider);
        TenantContext.set("tenant-a", true, true);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("文档未达上限放行并刷新配额指标")
    void checkDocUnderLimit() {
        jdbc.limits.put("doc_limit", 10L);
        jdbc.counts.put("COUNT(*) FROM documents", 3L);

        service.checkDoc("tenant-a");

        assertThat(registry.get("rag.tenant.quota.usage")
                .tag("tenant_id", "tenant-a").tag("quota_type", "doc").gauge().value()).isEqualTo(4.0d);
    }

    @Test
    @DisplayName("文档达到上限抛 1010 并生成 P25 工单")
    void checkDocOverLimit() {
        jdbc.limits.put("doc_limit", 5L);
        jdbc.counts.put("COUNT(*) FROM documents", 5L);

        assertThatThrownBy(() -> service.checkDoc("tenant-a"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.TENANT_QUOTA_EXCEEDED);
        verify(alarmService).createOrMerge(any(), any(), anyString());
    }

    @Test
    @DisplayName("分片额度超限拦截（导入流水线钩子）")
    void checkChunkOverLimit() {
        jdbc.limits.put("chunk_limit", 100L);
        jdbc.counts.put("COALESCE(SUM(chunk_count)", 100L);

        assertThatThrownBy(() -> service.checkChunk("tenant-a", 1L))
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("会话额度超限拦截")
    void checkSessionOverLimit() {
        jdbc.limits.put("session_limit", 2L);
        jdbc.counts.put("FROM sessions", 2L);

        assertThatThrownBy(() -> service.checkSession("tenant-a"))
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("模型调用日额度超限拦截")
    void consumeModelOverDailyLimit() {
        jdbc.limits.put("model_daily_limit", 2L);
        when(ops.get(anyString())).thenReturn("2");

        assertThatThrownBy(() -> service.consumeModel("tenant-a"))
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("导出未达上限时计数 +1")
    void consumeExportIncrements() {
        jdbc.limits.put("export_daily_limit", 10L);
        when(ops.get(anyString())).thenReturn(null);

        service.consumeExport("tenant-a");

        verify(ops).increment(anyString());
    }

    @Test
    @DisplayName("配额使用率 = 已用/上限")
    void usageComputesRatio() {
        jdbc.limits.put("doc_limit", 10L);
        jdbc.limits.put("chunk_limit", 100L);
        jdbc.limits.put("session_limit", 4L);
        jdbc.limits.put("export_daily_limit", 10L);
        jdbc.limits.put("model_daily_limit", 100L);
        jdbc.counts.put("COUNT(*) FROM documents", 5L);
        jdbc.counts.put("COALESCE(SUM(chunk_count)", 25L);
        jdbc.counts.put("FROM sessions", 1L);

        Map<String, TenantQuotaService.Usage> usage = service.usage("tenant-a");

        assertThat(usage.get("doc").used()).isEqualTo(5L);
        assertThat(usage.get("doc").ratio()).isEqualTo(0.5d);
        assertThat(usage.get("chunk").ratio()).isEqualTo(0.25d);
        assertThat(usage.get("session").ratio()).isEqualTo(0.25d);
    }

    @Test
    @DisplayName("租户表无记录时回退 Nacos 默认配额")
    void limitFallsBackToProperties() {
        assertThat(service.limit("tenant-b", "doc")).isEqualTo(properties.getQuota().getDocLimit());
        assertThat(service.limit("tenant-b", "model")).isEqualTo(properties.getQuota().getModelDailyLimit());
    }

    /** 假 JdbcTemplate：limits 命中 SELECT 列，counts 命中统计 SQL。 */
    static class FakeJdbc extends JdbcTemplate {

        final Map<String, Long> limits = new LinkedHashMap<>();
        final Map<String, Long> counts = new LinkedHashMap<>();

        @Override
        public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
            for (Map.Entry<String, Long> entry : counts.entrySet()) {
                if (sql.contains(entry.getKey())) {
                    return requiredType.cast(entry.getValue());
                }
            }
            return null;
        }

        @Override
        public <T> List<T> queryForList(String sql, Class<T> elementType, Object... args) {
            for (Map.Entry<String, Long> entry : limits.entrySet()) {
                if (sql.contains(entry.getKey())) {
                    return List.of(elementType.cast(entry.getValue()));
                }
            }
            return List.of();
        }
    }
}
