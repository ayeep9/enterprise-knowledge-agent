package com.rag.bridge.langchain4j.stream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P16 配置绑定：默认值、clamp 边界、嵌套对象缺失兜底。
 */
class StreamRoutePropertiesTest {

    @Test
    void defaultsMatchBaseline() {
        StreamRouteProperties properties = new StreamRouteProperties();
        assertThat(properties.legacyRouteEnabled()).isTrue();
        assertThat(properties.debugEnabled()).isTrue();
        assertThat(properties.getDebug().getMaxEntries()).isEqualTo(200);
        assertThat(properties.getDebug().getListLimit()).isEqualTo(50);
        assertThat(properties.getStress().getMaxConcurrency()).isEqualTo(8);
        assertThat(properties.getLegacyRoute().getFallbackMessage()).contains("/internal/agent/stream/chat");
    }

    @Test
    void clampsOutOfRangeValues() {
        StreamRouteProperties properties = new StreamRouteProperties();
        properties.getDebug().setMaxEntries(99999);
        properties.getDebug().setListLimit(0);
        properties.getStress().setMaxConcurrency(999);

        assertThat(properties.clampedMaxEntries()).isEqualTo(2000);
        assertThat(properties.clampedListLimit()).isEqualTo(1);
        assertThat(properties.clampedStressConcurrency()).isEqualTo(64);
    }

    @Test
    void nullNestedObjectsFallBackToDefaults() {
        StreamRouteProperties properties = new StreamRouteProperties();
        properties.setDebug(null);
        properties.setLegacyRoute(null);
        properties.setStress(null);

        assertThat(properties.debugEnabled()).isTrue();
        assertThat(properties.legacyRouteEnabled()).isTrue();
        assertThat(properties.getStress().getMaxConcurrency()).isEqualTo(8);
    }

    @Test
    void toggleChangesVisibilityImmediately() {
        StreamRouteProperties properties = new StreamRouteProperties();
        assertThat(properties.legacyRouteEnabled()).isTrue();
        properties.getLegacyRoute().setEnabled(false);
        assertThat(properties.legacyRouteEnabled()).isFalse();
        properties.getDebug().setEnabled(false);
        assertThat(properties.debugEnabled()).isFalse();
    }
}