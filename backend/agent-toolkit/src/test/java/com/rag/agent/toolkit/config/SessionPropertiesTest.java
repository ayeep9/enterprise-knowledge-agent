package com.rag.agent.toolkit.config;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 会话配置单测（P13）：TTL 计算与参数下限收敛。
 */
class SessionPropertiesTest {

    @Test
    void defaultsMatchContract() {
        SessionProperties properties = new SessionProperties();

        assertThat(properties.isEnabled()).isTrue();
        assertThat(properties.isAutoCompress()).isTrue();
        assertThat(properties.getTtlSeconds()).isEqualTo(604800);
        assertThat(properties.getMaxMessageCount()).isEqualTo(50);
        assertThat(properties.getCompressThreshold()).isEqualTo(3000);
        assertThat(properties.getKeepRecentMessages()).isEqualTo(6);
        assertThat(properties.getSummaryMaxChars()).isEqualTo(800);
        assertThat(properties.getCompressTimeoutMs()).isEqualTo(8000);
        assertThat(properties.isCleanupEnabled()).isTrue();
        assertThat(properties.isAsyncWrite()).isTrue();
    }

    @Test
    void ttlZeroMeansNeverExpire() {
        SessionProperties properties = new SessionProperties();
        properties.setTtlSeconds(0);

        assertThat(properties.expireAt(LocalDateTime.of(2026, 1, 1, 0, 0))).isNull();
        assertThat(properties.ttlMillis()).isZero();
    }

    @Test
    void ttlSecondsProducesExpireAt() {
        SessionProperties properties = new SessionProperties();
        properties.setTtlSeconds(60);
        LocalDateTime now = LocalDateTime.of(2026, 1, 1, 0, 0);

        assertThat(properties.expireAt(now)).isEqualTo(now.plusSeconds(60));
    }

    @Test
    void invalidValuesAreClamped() {
        SessionProperties properties = new SessionProperties();
        properties.setKeepRecentMessages(0);
        properties.setCompressThreshold(1);
        properties.setMaxMessageCount(1);
        properties.setMaxPageSize(0);

        assertThat(properties.clampedKeepRecent()).isEqualTo(1);
        assertThat(properties.clampedThreshold()).isEqualTo(200);
        assertThat(properties.clampedMaxMessages()).isEqualTo(2);
        assertThat(properties.clampedPageSize()).isEqualTo(1);
        properties.setCompressTimeoutMs(-1);
        assertThat(properties.clampedCompressTimeout()).isZero();
    }
}