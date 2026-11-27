package com.rag.gateway.ops;

/**
 * 单项依赖探测结果。
 *
 * @param name      依赖名（mysql/redis/milvus/minio/rabbitmq/nacos/flyway/config）
 * @param up        是否可用
 * @param latencyMs 探测耗时（毫秒）
 * @param detail    结果详情（失败原因截断 200 字符）
 */
public record ProbeResult(String name, boolean up, long latencyMs, String detail) {

    public static ProbeResult up(String name, long latencyMs, String detail) {
        return new ProbeResult(name, true, latencyMs, detail);
    }

    public static ProbeResult down(String name, long latencyMs, String detail) {
        String text = detail == null ? "" : detail;
        return new ProbeResult(name, false, latencyMs, text.length() <= 200 ? text : text.substring(0, 200));
    }
}
