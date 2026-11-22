package com.rag.kb.entity;

import java.util.List;

/**
 * ============================================================================
 * 导入任务状态 ImportTaskStatus（P17）
 * ----------------------------------------------------------------------------
 * PENDING（已建任务）/ UPLOADED（已存 MinIO 并已入队）/ PARSING / CHUNKING /
 * EMBEDDING / SUCCESS / FAILED（不可重试）/ DEAD（重试耗尽，进死信）。
 * ============================================================================
 */
public enum ImportTaskStatus {

    /** 已创建任务，尚未落对象存储。 */
    PENDING,
    /** 源文件已存 MinIO，消息已入队（等待消费）。 */
    UPLOADED,
    /** 正在解析文本。 */
    PARSING,
    /** 正在分片。 */
    CHUNKING,
    /** 正在向量化并写入 Milvus/BM25。 */
    EMBEDDING,
    /** 成功。 */
    SUCCESS,
    /** 不可重试失败（格式非法/文件损坏/解析为空）。 */
    FAILED,
    /** 重试耗尽，已进死信。 */
    DEAD;

    /** 活跃状态（占用并发额度）。 */
    public static final List<ImportTaskStatus> ACTIVE = List.of(PENDING, UPLOADED, PARSING, CHUNKING, EMBEDDING);

    /** 是否终态。 */
    public boolean terminal() {
        return this == SUCCESS || this == FAILED || this == DEAD;
    }
}
