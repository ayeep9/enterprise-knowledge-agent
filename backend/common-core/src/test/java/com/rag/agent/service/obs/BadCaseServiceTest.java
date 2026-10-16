package com.rag.agent.service.obs;

import com.rag.agent.config.ObsProperties;
import com.rag.agent.entity.BadCaseEntity;
import com.rag.agent.repository.BadCaseRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;

/**
 * BadCaseService 单元测试：坏例规则登记与指标计数联动。
 */
class BadCaseServiceTest {

    /** 坏例仓库 mock */
    private final BadCaseRepository repo = Mockito.mock(BadCaseRepository.class);

    /** 指标（真实内存聚合，验证计数联动） */
    private final MetricsService metrics = new MetricsService(new ObsProperties());

    /** 被测 */
    private final BadCaseService service =
            new BadCaseService(repo, new ObsProperties(), metrics);

    @Test
    void recordZeroHit_persistsEntityAndIncrementsMetric() {
        service.recordZeroHit("请假流程是什么？");

        ArgumentCaptor<BadCaseEntity> cap = ArgumentCaptor.forClass(BadCaseEntity.class);
        verify(repo).save(cap.capture());
        BadCaseEntity e = cap.getValue();
        assertEquals(BadCaseService.ZERO_HIT, e.getType());
        assertEquals("请假流程是什么？", e.getQuestion());
        assertNotNull(e.getCreatedAt());
        // 指标计数联动 +1
        assertEquals(1L, metrics.snapshot().badCaseCount());
    }

    @Test
    void recordToolError_persistsToolErrorType() {
        service.recordToolError("乌鲁木齐天气", "Open-Meteo 超时");

        ArgumentCaptor<BadCaseEntity> cap = ArgumentCaptor.forClass(BadCaseEntity.class);
        verify(repo).save(cap.capture());
        assertEquals(BadCaseService.TOOL_ERROR, cap.getValue().getType());
        assertEquals(1L, metrics.snapshot().badCaseCount());
    }

    @Test
    void badcaseZeroHitSwitchOff_noPersist() {
        ObsProperties props = new ObsProperties();
        props.setBadcaseZeroHit(false);
        BadCaseService off = new BadCaseService(repo, props, metrics);
        off.recordZeroHit("不该被登记");
        Mockito.verifyNoInteractions(repo);
    }
}
