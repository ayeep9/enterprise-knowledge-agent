package com.rag.kb.retrieval.cache.store;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ============================================================================
 * 内存字符串存储 InMemoryCacheStringStore（P20）
 * ----------------------------------------------------------------------------
 * 用途：
 *   1. 单测替身（硬约束 6：Redis 用 Stub，无需 Testcontainers）；
 *   2. 运行期兜底——当进程内没有 StringRedisTemplate（如纯 rag-service 单测形态
 *      或 Redis 自动装配被裁剪）时，L2 退化为「本进程内共享」，缓存仍可用、
 *      不阻断检索，只是失去多实例共享语义。
 * TTL 采用「写入时记截止时间戳 + 读时惰性删除」，不启后台线程。
 * ============================================================================
 */
public class InMemoryCacheStringStore implements CacheStringStore {

    private final Map<String, Entry> values = new ConcurrentHashMap<>();

    private final Map<String, Set<String>> sets = new ConcurrentHashMap<>();

    @Override
    public String get(String key) {
        Entry e = values.get(key);
        if (e == null) {
            return null;
        }
        if (e.expireAt > 0 && System.currentTimeMillis() > e.expireAt) {
            values.remove(key);
            return null;
        }
        return e.value;
    }

    @Override
    public void set(String key, String value, long ttlSeconds) {
        values.put(key, new Entry(value, System.currentTimeMillis() + ttlSeconds * 1000L));
    }

    @Override
    public long delete(Collection<String> keys) {
        long n = 0;
        if (keys == null) {
            return 0;
        }
        for (String k : keys) {
            if (values.remove(k) != null) {
                n++;
            }
            sets.remove(k);
        }
        return n;
    }

    @Override
    public void addToSet(String setKey, Collection<String> members, long ttlSeconds) {
        if (members == null || members.isEmpty()) {
            return;
        }
        sets.computeIfAbsent(setKey, k -> ConcurrentHashMap.newKeySet()).addAll(members);
    }

    @Override
    public Set<String> setMembers(String setKey) {
        Set<String> s = sets.get(setKey);
        return s == null ? Set.of() : new LinkedHashSet<>(s);
    }

    @Override
    public long countKeys(String prefix) {
        return values.keySet().stream().filter(k -> k.startsWith(prefix)).count();
    }

    @Override
    public long deleteByPrefix(String prefix) {
        Set<String> victims = new LinkedHashSet<>();
        for (String k : values.keySet()) {
            if (k.startsWith(prefix)) {
                victims.add(k);
            }
        }
        for (String k : sets.keySet()) {
            if (k.startsWith(prefix)) {
                victims.add(k);
            }
        }
        return delete(victims);
    }

    @Override
    public Set<String> scanKeys(String prefix) {
        Set<String> keys = new LinkedHashSet<>();
        for (String k : values.keySet()) {
            if (k.startsWith(prefix)) {
                keys.add(k);
            }
        }
        for (String k : sets.keySet()) {
            if (k.startsWith(prefix)) {
                keys.add(k);
            }
        }
        return keys;
    }

    /** 清空（单测隔离用）。 */
    public void clear() {
        values.clear();
        sets.clear();
    }

    /** 当前 key 数。 */
    public int size() {
        return values.size();
    }

    /** 带过期时间的值。 */
    private record Entry(String value, long expireAt) {
    }
}
