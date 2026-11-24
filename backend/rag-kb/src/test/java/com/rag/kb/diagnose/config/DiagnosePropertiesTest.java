package com.rag.kb.diagnose.config;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 诊断配置单测（P25 门禁⑤：阈值越界可收敛，热刷新键都有默认值）。
 */
class DiagnosePropertiesTest {

    @Test
    void defaultsMatchContract() {
        DiagnoseProperties props = new DiagnoseProperties();
        assertFalse(props.isEnabled());
        assertEquals(5, props.effectiveWindowMinutes());
        assertEquals(5_000, props.effectiveMaxSamples());
        assertEquals(5, props.effectiveMinSamples());
        assertEquals(60, props.effectiveDedupeSeconds());
        assertEquals(50, props.effectiveMaxOpenTickets());
        assertEquals(50, props.effectiveMaxPageSize());
        assertEquals(2_000, props.effectiveExportMaxRows());
        assertEquals(120, props.effectiveLockTtlSeconds());
        assertTrue(props.isAuditEnabled());
        assertTrue(props.isMetricsEnabled());
        assertTrue(props.getRules().isEmpty());
    }

    @Test
    void clampsWindowAndSamples() {
        DiagnoseProperties props = new DiagnoseProperties();
        props.setWindowMinutes(0);
        assertEquals(1, props.effectiveWindowMinutes());
        props.setWindowMinutes(99_999);
        assertEquals(1440, props.effectiveWindowMinutes());
        props.setMaxSamples(1);
        assertEquals(100, props.effectiveMaxSamples());
        props.setMaxSamples(999_999);
        assertEquals(100_000, props.effectiveMaxSamples());
        props.setMinSamples(0);
        assertEquals(1, props.effectiveMinSamples());
    }

    @Test
    void clampsPageExportAndLock() {
        DiagnoseProperties props = new DiagnoseProperties();
        props.setMaxPageSize(0);
        assertEquals(1, props.effectiveMaxPageSize());
        props.setMaxPageSize(999);
        assertEquals(200, props.effectiveMaxPageSize());
        props.setExportMaxRows(0);
        assertEquals(1, props.effectiveExportMaxRows());
        props.setExportMaxRows(999_999);
        assertEquals(20_000, props.effectiveExportMaxRows());
        props.setLockTtlSeconds(1);
        assertEquals(10, props.effectiveLockTtlSeconds());
        props.setLockTtlSeconds(99_999);
        assertEquals(3600, props.effectiveLockTtlSeconds());
        props.setDedupeSeconds(-5);
        assertEquals(0, props.effectiveDedupeSeconds());
    }

    @Test
    void windowStartUsesEffectiveMinutes() {
        DiagnoseProperties props = new DiagnoseProperties();
        props.setWindowMinutes(10);
        LocalDateTime now = LocalDateTime.of(2026, 11, 24, 12, 0);
        assertEquals(now.minusMinutes(10), props.windowStart(now));
    }

    @Test
    void ruleEnabledIsCaseInsensitiveAndDefaultsTrue() {
        DiagnoseProperties props = new DiagnoseProperties();
        assertTrue(props.isRuleEnabled("LOW_RECALL"));
        assertTrue(props.isRuleEnabled(null));
        Map<String, Boolean> rules = new LinkedHashMap<>();
        rules.put("low_recall", false);
        rules.put("CACHE_HIT_DROP", true);
        props.setRules(rules);
        assertFalse(props.isRuleEnabled("LOW_RECALL"));
        assertFalse(props.isRuleEnabled("low_recall"));
        assertTrue(props.isRuleEnabled("CACHE_HIT_DROP"));
        assertTrue(props.isRuleEnabled("UNKNOWN_RULE"));
    }

    @Test
    void nullRuleValueTreatedAsEnabled() {
        DiagnoseProperties props = new DiagnoseProperties();
        Map<String, Boolean> rules = new LinkedHashMap<>();
        rules.put("performance", null);
        props.setRules(rules);
        assertTrue(props.isRuleEnabled("performance"));
    }

    @Test
    void maxOpenTicketsPassThroughForZeroMeaningUnlimited() {
        DiagnoseProperties props = new DiagnoseProperties();
        props.setMaxOpenTickets(0);
        assertEquals(0, props.effectiveMaxOpenTickets());
    }
}
