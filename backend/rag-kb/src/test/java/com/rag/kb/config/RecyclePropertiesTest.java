package com.rag.kb.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P18 回收站配置单测（门禁⑥）：默认值 + 边界钳制，保证 Nacos 误配不会把文档秒删。
 */
class RecyclePropertiesTest {

    @Test
    @DisplayName("默认值：总开关/快照/7 天 TTL/定时清理开启")
    void defaultsAreSafe() {
        RecycleProperties props = new RecycleProperties();

        assertTrue(props.isEnabled());
        assertTrue(props.isSnapshotEnabled());
        assertTrue(props.isCleanEnabled());
        assertEquals(604800L, props.effectiveTtlSeconds());
        assertEquals(50, props.effectiveMaxBatch());
        assertEquals(5, props.effectiveMaxSnapshots());
        assertEquals(60000L, props.effectiveCleanFixedDelayMs());
        assertEquals(30000L, props.effectiveCleanInitialDelayMs());
        assertEquals(300L, props.effectiveLockTtlSeconds());
    }

    @Test
    @DisplayName("TTL 下限 60 秒（误配 1 秒不会立即硬删）")
    void ttlIsClampedToMinimum() {
        RecycleProperties props = new RecycleProperties();
        props.setTtlSeconds(1L);

        assertEquals(60L, props.effectiveTtlSeconds());
    }

    @Test
    @DisplayName("单批上限钳制到 1..500")
    void maxBatchIsClamped() {
        RecycleProperties props = new RecycleProperties();
        props.setMaxBatch(0);
        assertEquals(1, props.effectiveMaxBatch());

        props.setMaxBatch(9999);
        assertEquals(500, props.effectiveMaxBatch());

        props.setMaxBatch(77);
        assertEquals(77, props.effectiveMaxBatch());
    }

    @Test
    @DisplayName("快照上限钳制到 1..50")
    void maxSnapshotsIsClamped() {
        RecycleProperties props = new RecycleProperties();
        props.setMaxSnapshots(-3);
        assertEquals(1, props.effectiveMaxSnapshots());

        props.setMaxSnapshots(500);
        assertEquals(50, props.effectiveMaxSnapshots());
    }

    @Test
    @DisplayName("调度节奏与锁 TTL 钳制：间隔≥5s、首次延迟≥1s、锁≥30s")
    void scheduleAndLockAreClamped() {
        RecycleProperties props = new RecycleProperties();
        props.setCleanFixedDelayMs(10L);
        props.setCleanInitialDelayMs(1L);
        props.setLockTtlSeconds(1L);

        assertEquals(5000L, props.effectiveCleanFixedDelayMs());
        assertEquals(1000L, props.effectiveCleanInitialDelayMs());
        assertEquals(30L, props.effectiveLockTtlSeconds());
    }
}
