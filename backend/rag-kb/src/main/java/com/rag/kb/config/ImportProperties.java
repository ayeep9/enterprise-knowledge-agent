package com.rag.kb.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 * 知识库导入配置 ImportProperties（P17，前缀 ai.kb.import）
 * ----------------------------------------------------------------------------
 * 全部键均可由 Nacos 下发并热刷新（ConfigurationPropertiesRebinder 就地重绑，
 * 无需重启）：白名单、单文件上限、批量上限、并发阈值、重试次数、退避间隔、死信开关。
 * ============================================================================
 */
@Data
@ConfigurationProperties(prefix = "ai.kb.import")
public class ImportProperties {

    /** 导入总开关（false=入口关闭，上传直接拒绝）。 */
    private boolean enabled = true;

    /** MQ 异步开关（false=不装配 MQ Bean，任务停留在 UPLOADED，软回滚用）。 */
    private boolean mqEnabled = true;

    /** 监听容器是否自动启动（运维临时停消费用）。 */
    private boolean listenerAutoStartup = true;

    /** 文件类型白名单（小写，不含点）。 */
    private List<String> allowedExtensions = new ArrayList<>(List.of("pdf", "md", "docx", "txt"));

    /** 单文件大小上限（字节，默认 50MB）。 */
    private long maxFileSizeBytes = 50L * 1024 * 1024;

    /** 单次批量上传文件数上限。 */
    private int maxBatchCount = 10;

    /** 并发导入任务上限（PENDING~EMBEDDING 计数，超过则拒绝新上传）。 */
    private int maxConcurrentTasks = 4;

    /** 最大尝试次数（含首次；3 = 首次 + 2 次重试）。 */
    private int maxRetry = 3;

    /** 首次重试退避（毫秒），后续按 2 的幂递增。 */
    private long retryBackoffMs = 3000;

    /** 退避封顶（毫秒）。 */
    private long maxBackoffMs = 60000;

    /** 死信开关（false=不重试不落死信，直接 FAILED）。 */
    private boolean deadLetterEnabled = true;

    /** 单页最大返回条数。 */
    private int maxPageSize = 100;

    /** 生效的最大尝试次数（至少 1）。 */
    public int effectiveMaxRetry() {
        return Math.max(1, maxRetry);
    }

    /** 生效的单文件上限（至少 1KB）。 */
    public long effectiveMaxFileSizeBytes() {
        return Math.max(1024L, maxFileSizeBytes);
    }

    /** 生效的并发阈值（至少 1）。 */
    public int effectiveMaxConcurrentTasks() {
        return Math.max(1, maxConcurrentTasks);
    }

    /** 生效的批量上限（至少 1）。 */
    public int effectiveMaxBatchCount() {
        return Math.max(1, maxBatchCount);
    }

    /** 生效的分页上限（至少 1）。 */
    public int effectiveMaxPageSize() {
        return Math.max(1, maxPageSize);
    }

    /** 规范化白名单（小写去点去空）。 */
    public List<String> normalizedExtensions() {
        List<String> out = new ArrayList<>();
        if (allowedExtensions != null) {
            for (String e : allowedExtensions) {
                if (e == null || e.isBlank()) {
                    continue;
                }
                String v = e.trim().toLowerCase();
                if (v.startsWith(".")) {
                    v = v.substring(1);
                }
                if (!v.isBlank()) {
                    out.add(v);
                }
            }
        }
        return out;
    }
}
