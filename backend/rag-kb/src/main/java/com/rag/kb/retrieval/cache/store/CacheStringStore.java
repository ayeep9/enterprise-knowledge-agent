package com.rag.kb.retrieval.cache.store;

import java.util.Collection;
import java.util.Set;

/**
 * ============================================================================
 * 缓存字符串存储抽象 CacheStringStore（P20）
 * ----------------------------------------------------------------------------
 * 为什么加一层薄抽象：
 *   1. 生产实现 {@link RedisStringStore} 复用项目已有的 StringRedisTemplate，
 *      不新增 Redis 客户端（与 P12 限流一致）；
 *   2. 单测用内存 Stub（StubCacheStringStore）替代 Redis，满足硬约束 6
 *      「Redis 使用 Stub」且单测无需 Testcontainers / 外部依赖；
 *   3. L2 实现只依赖这 7 个原语，方便后续替换为 Redisson / 集群客户端。
 *
 * 约定：所有方法「尽力而为」——Redis 异常由调用方（RedisDistributedCache）
 * 统一 catch 并降级，本层不做重试、不抛业务异常。
 * ============================================================================
 */
public interface CacheStringStore {

    /**
     * 读取字符串。
     *
     * @param key key
     * @return 值（不存在返回 null）
     */
    String get(String key);

    /**
     * 写入字符串并设置 TTL。
     *
     * @param key        key
     * @param value      值
     * @param ttlSeconds 过期秒数
     */
    void set(String key, String value, long ttlSeconds);

    /**
     * 删除若干 key。
     *
     * @param keys key 集合
     * @return 实际删除数量
     */
    long delete(Collection<String> keys);

    /**
     * 向集合追加成员并刷新集合 TTL。
     *
     * @param setKey    集合 key
     * @param members   成员
     * @param ttlSeconds 过期秒数
     */
    void addToSet(String setKey, Collection<String> members, long ttlSeconds);

    /**
     * 读取集合全部成员。
     *
     * @param setKey 集合 key
     * @return 成员集合（不存在返回空集合）
     */
    Set<String> setMembers(String setKey);

    /**
     * 按前缀统计 key 数量（SCAN，最多扫描 20000 个 key）。
     *
     * @param prefix key 前缀
     * @return 数量
     */
    long countKeys(String prefix);

    /**
     * 按前缀批量删除 key（SCAN + 分批 DEL，最多扫描 20000 个 key）。
     *
     * @param prefix key 前缀
     * @return 删除数量
     */
    long deleteByPrefix(String prefix);

    /**
     * 按前缀列出 key（SCAN，最多 20000 个；P20 空间级失效兜底用）。
     *
     * @param prefix key 前缀
     * @return key 集合（不存在返回空集合）
     */
    Set<String> scanKeys(String prefix);
}
