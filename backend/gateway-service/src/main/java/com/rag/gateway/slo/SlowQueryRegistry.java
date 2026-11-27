package com.rag.gateway.slo;

import java.time.Duration;

import org.springframework.stereotype.Component;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

/**
 * ============================================================================
 * 慢查询登记表 SlowQueryRegistry（P31 门禁②）
 * ----------------------------------------------------------------------------
 * 记录「最近被判定为慢」的问题指纹（租户|归一化问题），TTL 10 分钟。
 * 同一问题再次到来时直接路由慢查询池，实现「超时请求自动切独立慢线程池」，
 * 且不影响其他问题走正常池。
 * ============================================================================
 */
@Component
public class SlowQueryRegistry {

    private final Cache<String, Boolean> slowQueries = Caffeine.newBuilder()
            .maximumSize(20_000).expireAfterWrite(Duration.ofMinutes(10)).build();

    /** 标记慢问题。 */
    public void markSlow(String tenantId, String query) {
        String key = key(tenantId, query);
        if (!key.isEmpty()) {
            slowQueries.put(key, Boolean.TRUE);
        }
    }

    /** 是否已知慢问题。 */
    public boolean isSlow(String tenantId, String query) {
        String key = key(tenantId, query);
        return !key.isEmpty() && slowQueries.getIfPresent(key) != null;
    }

    /** 清空。 */
    public void reset() {
        slowQueries.invalidateAll();
    }

    private static String key(String tenantId, String query) {
        String q = HotKeyDetector.normalize(query);
        return q.isEmpty() ? "" : (tenantId == null ? "tenant-default" : tenantId) + "|" + q;
    }
}
