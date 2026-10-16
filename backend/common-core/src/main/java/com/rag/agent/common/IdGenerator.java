package com.rag.agent.common;

import java.util.UUID;

/**
 * ============================================================================
 * ID / TraceId 生成器 IdGenerator（契约 §4 公共层）
 * ----------------------------------------------------------------------------
 * 职责：
 *   生成 traceId（全链路追踪标识）与对象名（MinIO objectName）。
 *
 * 演示代码（Demo）：
 *   - traceId 使用 UUID（36 位短横线形式），无时序性；
 * 生产推荐写法（Prod）：
 *   - 接入 Sleuth/Micrometer Tracing，traceId 贯穿网关→应用→DB→LLM 调用；
 *   - 大数据量下分布式 ID 推荐雪花算法（Snowflake），替代 UUID 的无序性。
 */
public final class IdGenerator {

    /** 工具类禁止实例化 */
    private IdGenerator() {
    }

    /**
     * 生成 traceId（UUID 去短横线，32 位小写十六进制）。
     *
     * @return 32 位 traceId
     */
    public static String traceId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * 生成 MinIO 对象名：按日期分桶目录，避免单目录文件过多。
     *
     * @param originalFilename 用户上传的原始文件名（仅取后缀）
     * @return 形如 2026/10/14/{uuid}.pdf 的对象路径
     */
    public static String objectName(String originalFilename) {
        String ext = "";
        if (originalFilename != null && originalFilename.contains(".")) {
            ext = originalFilename.substring(originalFilename.lastIndexOf('.'));
        }
        java.time.LocalDate now = java.time.LocalDate.now();
        return String.format("%d/%02d/%02d/%s%s",
                now.getYear(), now.getMonthValue(), now.getDayOfMonth(),
                UUID.randomUUID().toString().replace("-", ""), ext);
    }
}
