package com.rag.gateway.slo;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import lombok.extern.slf4j.Slf4j;

/**
 * ============================================================================
 * 热点 Key 检测器 HotKeyDetector（P31 门禁③）
 * ----------------------------------------------------------------------------
 * 本地 Caffeine 滑动窗口（写入后窗口秒过期）统计 query/kb 命中次数，
 * 可选叠加 Redis INCR 做多实例共享计数（Redis 异常自动降级为本地口径），
 * 两者均为窗口累计值，判定时取 max 而非相加，避免同一请求被计两次。
 * 热点判定：窗口内次数 ≥ threshold；命中后由调用方决定「缓存兜底 / 限流拒绝」。
 * ============================================================================
 */
@Slf4j
@Component
public class HotKeyDetector {

    /** 归一化问题文本（去首尾空白、压缩连续空白、限长 200）。 */
    public static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim().replaceAll("\\s+", " ");
        return s.length() > 200 ? s.substring(0, 200) : s;
    }

    /** 检测结果。 */
    public record Hit(String keyType, String key, long count, boolean hot) {
    }

    /** 热点档案（大盘展示）。 */
    private record HotInfo(String keyType, String key, String tenantId, long count, long hotAt) {
    }

    private final SloProperties properties;

    private final ObjectProvider<StringRedisTemplate> redisProvider;

    private final Cache<String, AtomicLong> counters;

    private final Cache<String, HotInfo> hotCache;

    public HotKeyDetector(SloProperties properties, ObjectProvider<StringRedisTemplate> redisProvider) {
        this.properties = properties;
        this.redisProvider = redisProvider;
        this.counters = Caffeine.newBuilder().maximumSize(50_000)
                .expireAfterWrite(Duration.ofSeconds(Math.max(1, properties.getHotkey().getWindowSeconds())))
                .build();
        this.hotCache = Caffeine.newBuilder().maximumSize(10_000)
                .expireAfterWrite(Duration.ofSeconds(Math.max(1, properties.getHotkey().getTtlSeconds())))
                .build();
    }

    /**
     * 记一次命中并判定是否热点。
     *
     * @param keyType  类型（query/kb）
     * @param rawKey   原始 key
     * @param tenantId 租户
     * @return 检测结果
     */
    public Hit hit(String keyType, String rawKey, String tenantId) {
        String key = normalize(rawKey);
        String cacheKey = keyType + "|" + tenantId + "|" + key;
        long local = counters.get(cacheKey, k -> new AtomicLong()).incrementAndGet();
        // 本地计数与 Redis 计数都是「窗口内累计值」，不能相加（会双计导致首跳即热点），
        // 多实例场景取两者最大值近似共享口径；Redis 不可用即退化为纯本地计数。
        long total = Math.max(local, redisHit(keyType, tenantId, key));
        boolean hot = total >= properties.getHotkey().getThreshold();
        if (hot) {
            hotCache.put(cacheKey, new HotInfo(keyType, key, tenantId, total, System.currentTimeMillis()));
        }
        return new Hit(keyType, key, total, hot);
    }

    /**
     * 当前热点清单。
     *
     * @param tenantId 租户过滤（空=全部）
     * @return 列表
     */
    public List<Map<String, Object>> hotList(String tenantId) {
        long now = System.currentTimeMillis();
        long windowMs = Math.max(1, properties.getHotkey().getWindowSeconds()) * 1000L;
        List<Map<String, Object>> out = new ArrayList<>();
        hotCache.asMap().forEach((k, info) -> {
            if (tenantId != null && !tenantId.isBlank() && !tenantId.equals(info.tenantId())) {
                return;
            }
            if (now - info.hotAt() > windowMs) {
                return;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("keyType", info.keyType());
            m.put("key", info.key());
            m.put("tenantId", info.tenantId());
            m.put("count", info.count());
            m.put("hotAt", info.hotAt());
            out.add(m);
        });
        return out;
    }

    /** 清空（测试/演练）。 */
    public void reset() {
        counters.invalidateAll();
        hotCache.invalidateAll();
    }

    private long redisHit(String keyType, String tenantId, String key) {
        if (!properties.getHotkey().isRedisEnabled()) {
            return 0;
        }
        StringRedisTemplate redis = redisProvider.getIfAvailable();
        if (redis == null) {
            return 0;
        }
        try {
            String bucket = "rag:slo:hotkey:" + keyType + ":" + tenantId + ":" + md5(key);
            Long value = redis.opsForValue().increment(bucket);
            redis.expire(bucket, Math.max(1, properties.getHotkey().getWindowSeconds()) * 2L, TimeUnit.SECONDS);
            return value == null ? 0 : value;
        } catch (RuntimeException e) {
            log.debug("[slo] Redis 热点计数不可用，降级本地口径: {}", e.getMessage());
            return 0;
        }
    }

    private static String md5(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : bytes) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(value.hashCode());
        }
    }
}
