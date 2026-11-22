package com.rag.kb.retrieval.cache.store;

import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * ============================================================================
 * Redis 字符串存储 RedisStringStore（P20，L2 底层）
 * ----------------------------------------------------------------------------
 * 复用项目已有 StringRedisTemplate（RedisConnectionFactory 由 Spring Boot
 * 自动装配，本项目未排除 RedisAutoConfiguration），不新增客户端、不新增库。
 *
 * SCAN 上限 20000：项目规模下缓存 key 远小于该值，避免全库阻塞（禁用 KEYS）。
 * ============================================================================
 */
@Slf4j
public class RedisStringStore implements CacheStringStore {

    /** 单次 SCAN 建议返回条数。 */
    private static final int SCAN_COUNT = 500;

    /** SCAN 安全上限（防止误用大前缀扫描拖垮 Redis）。 */
    private static final int MAX_SCAN_KEYS = 20000;

    private final StringRedisTemplate redis;

    /**
     * 构造注入。
     *
     * @param redis 项目已有 StringRedisTemplate
     */
    public RedisStringStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public String get(String key) {
        return redis.opsForValue().get(key);
    }

    @Override
    public void set(String key, String value, long ttlSeconds) {
        redis.opsForValue().set(key, value, Duration.ofSeconds(Math.max(1L, ttlSeconds)));
    }

    @Override
    public long delete(Collection<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return 0L;
        }
        Long n = redis.delete(new ArrayList<>(keys));
        return n == null ? 0L : n;
    }

    @Override
    public void addToSet(String setKey, Collection<String> members, long ttlSeconds) {
        if (members == null || members.isEmpty()) {
            return;
        }
        redis.opsForSet().add(setKey, members.toArray(new String[0]));
        redis.expire(setKey, Duration.ofSeconds(Math.max(1L, ttlSeconds)));
    }

    @Override
    public Set<String> setMembers(String setKey) {
        Set<String> members = redis.opsForSet().members(setKey);
        return members == null ? Set.of() : members;
    }

    @Override
    public long countKeys(String prefix) {
        long count = 0L;
        for (String ignored : scan(prefix)) {
            count++;
        }
        return count;
    }

    @Override
    public long deleteByPrefix(String prefix) {
        List<String> keys = scan(prefix);
        if (keys.isEmpty()) {
            return 0L;
        }
        long deleted = 0L;
        for (int i = 0; i < keys.size(); i += 200) {
            List<String> batch = keys.subList(i, Math.min(keys.size(), i + 200));
            deleted += delete(batch);
        }
        log.info("[RetrievalCache] 按前缀清空 L2 key prefix={} deleted={}", prefix, deleted);
        return deleted;
    }

    @Override
    public Set<String> scanKeys(String prefix) {
        return new LinkedHashSet<>(scan(prefix));
    }

    /**
     * SCAN 指定前缀的 key（有上限，避免全库阻塞）。
     *
     * @param prefix key 前缀
     * @return key 列表
     */
    private List<String> scan(String prefix) {
        List<String> keys = new ArrayList<>();
        ScanOptions options = ScanOptions.scanOptions()
                .match((prefix == null ? "" : prefix) + "*")
                .count(SCAN_COUNT)
                .build();
        try (Cursor<String> cursor = redis.scan(options)) {
            while (cursor.hasNext() && keys.size() < MAX_SCAN_KEYS) {
                keys.add(cursor.next());
            }
        } catch (Exception e) {
            log.warn("[RetrievalCache] SCAN 失败（按 0 处理） prefix={} err={}", prefix, e.getMessage());
        }
        return new LinkedHashSet<>(keys).stream().toList();
    }
}
