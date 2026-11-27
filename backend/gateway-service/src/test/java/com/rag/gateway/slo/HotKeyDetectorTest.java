package com.rag.gateway.slo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 热点 Key 检测单测（P31 门禁③）：归一化、阈值触发、热点清单、清理，Redis 缺失时本地降级。
 */
@SuppressWarnings("unchecked")
class HotKeyDetectorTest {

    private SloProperties properties;

    private HotKeyDetector detector;

    @BeforeEach
    void setUp() {
        properties = new SloProperties();
        properties.getHotkey().setThreshold(3);
        properties.getHotkey().setWindowSeconds(60);
        properties.getHotkey().setTtlSeconds(300);
        properties.getHotkey().setRedisEnabled(false);
        ObjectProvider<StringRedisTemplate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        detector = new HotKeyDetector(properties, provider);
    }

    @Test
    @DisplayName("归一化压缩空白并限长 200")
    void normalize() {
        assertThat(HotKeyDetector.normalize("  报销   流程  ")).isEqualTo("报销 流程");
        assertThat(HotKeyDetector.normalize(null)).isEmpty();
        assertThat(HotKeyDetector.normalize("x".repeat(300))).hasSize(200);
    }

    @Test
    @DisplayName("窗口内达到阈值才判定热点，未达阈值不触发")
    void thresholdTriggers() {
        assertThat(detector.hit("query", "如何报销", "tenant-a").hot()).isFalse();
        assertThat(detector.hit("query", "如何报销", "tenant-a").hot()).isFalse();
        HotKeyDetector.Hit hit = detector.hit("query", "如何报销", "tenant-a");
        assertThat(hit.hot()).isTrue();
        assertThat(hit.count()).isEqualTo(3);
        assertThat(hit.key()).isEqualTo("如何报销");
        assertThat(hit.keyType()).isEqualTo("query");
    }

    @Test
    @DisplayName("不同租户/不同类型计数互相隔离")
    void isolationByTenantAndType() {
        detector.hit("query", "热点问题", "tenant-a");
        detector.hit("query", "热点问题", "tenant-a");
        assertThat(detector.hit("query", "热点问题", "tenant-b").hot()).isFalse();
        assertThat(detector.hit("kb", "热点问题", "tenant-a").hot()).isFalse();
    }

    @Test
    @DisplayName("热点清单按租户过滤，reset 后计数与清单清空")
    void hotListAndReset() {
        for (int i = 0; i < 3; i++) {
            detector.hit("query", "热点A", "tenant-a");
        }
        for (int i = 0; i < 3; i++) {
            detector.hit("query", "热点B", "tenant-b");
        }
        List<Map<String, Object>> all = detector.hotList(null);
        assertThat(all).hasSize(2);
        assertThat(detector.hotList("tenant-a")).hasSize(1)
                .first().satisfies(m -> assertThat(m.get("key")).isEqualTo("热点A"));
        detector.reset();
        assertThat(detector.hotList(null)).isEmpty();
        assertThat(detector.hit("query", "热点A", "tenant-a").count()).isEqualTo(1);
    }
@Test
    @DisplayName("Redis 与本地均为累计值时取最大值，首跳不会因双计误判热点")
    void redisCountNotDoubleCounted() {
        SloProperties p = new SloProperties();
        p.getHotkey().setThreshold(2);
        p.getHotkey().setWindowSeconds(60);
        p.getHotkey().setTtlSeconds(300);
        p.getHotkey().setRedisEnabled(true);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        org.springframework.data.redis.core.ValueOperations<String, String> ops = mock(
                org.springframework.data.redis.core.ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.increment(org.mockito.ArgumentMatchers.anyString())).thenReturn(1L, 2L);
        ObjectProvider<StringRedisTemplate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(redis);
        HotKeyDetector redisDetector = new HotKeyDetector(p, provider);

        HotKeyDetector.Hit first = redisDetector.hit("query", "报销流程", "tenant-a");
        assertThat(first.count()).isEqualTo(1);
        assertThat(first.hot()).isFalse();
        HotKeyDetector.Hit second = redisDetector.hit("query", "报销流程", "tenant-a");
        assertThat(second.count()).isEqualTo(2);
        assertThat(second.hot()).isTrue();
    }
}
