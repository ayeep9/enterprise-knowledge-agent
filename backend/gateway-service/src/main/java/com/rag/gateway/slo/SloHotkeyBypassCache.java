package com.rag.gateway.slo;

import java.time.Duration;

import org.springframework.stereotype.Component;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

/**
 * ============================================================================
 * 热点兜底缓存 SloHotkeyBypassCache（P31 门禁③）
 * ----------------------------------------------------------------------------
 * 缓存最近一次成功回答，key = 租户|用户|归一化问题。
 * 必须包含租户与用户：不同用户的文档可见范围不同，跨用户复用会越权泄露内容。
 * ============================================================================
 */
@Component
public class SloHotkeyBypassCache {

    private final Cache<String, String> cache;

    public SloHotkeyBypassCache(SloProperties properties) {
        this.cache = Caffeine.newBuilder().maximumSize(1_000)
                .expireAfterWrite(Duration.ofSeconds(Math.max(1, properties.getHotkey().getBypassTtlSeconds())))
                .build();
    }

    /** 读缓存。 */
    public String get(String key) {
        return cache.getIfPresent(key);
    }

    /** 写缓存。 */
    public void put(String key, String reply) {
        if (reply != null && !reply.isBlank()) {
            cache.put(key, reply);
        }
    }

    /** 清空。 */
    public void reset() {
        cache.invalidateAll();
    }
}
