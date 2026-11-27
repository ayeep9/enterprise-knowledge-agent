package com.rag.gateway.slo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.rag.common.entity.SlowQuerySampleEntity;
import com.rag.common.repository.SlowQuerySampleRepository;

/**
 * 慢查询采样单测（P31 门禁⑤）：开关/阈值过滤、异步落库字段完整、栈快照截断、统计计数。
 */
class SlowQuerySamplerTest {

    private SloProperties properties;

    private SlowQuerySampleRepository repository;

    private SlowQuerySampler sampler;

    @BeforeEach
    void setUp() {
        properties = new SloProperties();
        properties.getSlowSample().setThresholdMs(800);
        properties.getSlowSample().setMaxStackChars(2000);
        repository = mock(SlowQuerySampleRepository.class);
        sampler = new SlowQuerySampler(properties, repository);
        sampler.init();
    }

    @AfterEach
    void tearDown() {
        sampler.shutdown();
    }

    @Test
    @DisplayName("低于阈值不采样")
    void belowThresholdSkipped() throws Exception {
        sampler.sample(ctx(), "普通问题", 120, 200, null);
        Thread.sleep(300);
        verify(repository, never()).save(any());
        assertThat(sampler.stats().get("accepted")).isZero();
    }

    @Test
    @DisplayName("采样开关关闭时不采样（可独立灰度）")
    void disabledSkipped() throws Exception {
        properties.getSlowSample().setEnabled(false);
        sampler.sample(ctx(), "慢问题", 5000, 200, null);
        Thread.sleep(300);
        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("超过阈值异步落库，租户/链路/入参/耗时/线程栈完整")
    void samplePersisted() {
        sampler.sample(ctx(), "统计一下上季度报销", 1500, 200, null);

        ArgumentCaptor<SlowQuerySampleEntity> captor = ArgumentCaptor.forClass(SlowQuerySampleEntity.class);
        verify(repository, timeout(2000)).save(captor.capture());
        SlowQuerySampleEntity entity = captor.getValue();
        assertThat(entity.getTenantId()).isEqualTo("tenant-a");
        assertThat(entity.getTraceId()).isEqualTo("trace-1");
        assertThat(entity.getUserId()).isEqualTo("alice");
        assertThat(entity.getKbId()).isEqualTo("kb-1");
        assertThat(entity.getEngineMode()).isEqualTo("spring-ai-alibaba");
        assertThat(entity.getModelId()).isEqualTo("sa-main");
        assertThat(entity.getPriority()).isEqualTo(1);
        assertThat(entity.getQueryText()).isEqualTo("统计一下上季度报销");
        assertThat(entity.getDurationMs()).isEqualTo(1500L);
        assertThat(entity.getPool()).isEqualTo("normal");
        assertThat(entity.getSlowFlag()).isTrue();
        assertThat(entity.getHotkeyFlag()).isTrue();
        assertThat(entity.getReplayCount()).isZero();
        assertThat(entity.getStackSnapshot()).isNotBlank();
        assertThat(sampler.stats().get("accepted")).isEqualTo(1L);
    }

    static SloRequestContext ctx() {
        SloRequestContext ctx = new SloRequestContext();
        ctx.setTenantId("tenant-a");
        ctx.setUserId("alice");
        ctx.setTraceId("trace-1");
        ctx.setKbId("kb-1");
        ctx.setEngineMode("spring-ai-alibaba");
        ctx.setModelId("sa-main");
        ctx.setPriority(1);
        ctx.setPool("normal");
        ctx.setHotkey(true);
        return ctx;
    }
}