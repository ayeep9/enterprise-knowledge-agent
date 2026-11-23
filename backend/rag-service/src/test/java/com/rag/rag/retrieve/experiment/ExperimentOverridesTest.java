package com.rag.rag.retrieve.experiment;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ExperimentOverrides 单测（P22 门禁⑤：在线切量/停用/一键关闭，重启即回 Nacos）。
 */
class ExperimentOverridesTest {

    @Test
    void updateStopAndReset() {
        ExperimentOverrides overrides = new ExperimentOverrides();
        assertNull(overrides.percentOf("exp1"));
        assertNull(overrides.enabledOf("exp1"));

        overrides.update("exp1", 42, false);
        assertEquals(42, overrides.percentOf("exp1"));
        assertEquals(Boolean.FALSE, overrides.enabledOf("exp1"));
        assertFalse(overrides.isStoppedAll());

        overrides.reset();
        assertNull(overrides.percentOf("exp1"));
        assertNull(overrides.enabledOf("exp1"));
    }

    @Test
    void stopAndStopAll() {
        ExperimentOverrides overrides = new ExperimentOverrides();
        overrides.update("exp1", 30, true);
        overrides.stop("exp1");
        assertEquals(Boolean.FALSE, overrides.enabledOf("exp1"), "stop 等价 enabled=false");
        assertFalse(overrides.isStoppedAll());

        overrides.stopAll();
        assertTrue(overrides.isStoppedAll());
        assertFalse(overrides.snapshot().isEmpty());
    }
}
