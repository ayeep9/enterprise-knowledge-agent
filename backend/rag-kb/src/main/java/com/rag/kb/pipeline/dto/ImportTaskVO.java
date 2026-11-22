package com.rag.kb.pipeline.dto;

import com.rag.kb.entity.KbImportTaskEntity;

import java.time.format.DateTimeFormatter;

/**
 * ============================================================================
 * 导入任务视图 ImportTaskVO（P17）
 * ----------------------------------------------------------------------------
 * 对外返回完整状态：状态、失败原因/分类、重试次数、分片总数/成功数、文档 ID、
 * 死信标记（dead=true 可调 /retry 重推）。
 * ============================================================================
 *
 * @param taskId     任务 ID
 * @param kbId       知识库空间
 * @param traceId    链路 ID
 * @param filename   原始文件名
 * @param title      标题
 * @param status     状态
 * @param errorType  异常分类
 * @param errorMsg   失败原因
 * @param retryCount 已重试次数
 * @param chunkTotal 分片总数
 * @param chunkDone  成功分片数
 * @param docId      文档 ID
 * @param fileSize   文件大小
 * @param dead       是否死信
 * @param success    是否成功
 * @param createdAt  创建时间
 * @param updatedAt  更新时间
 * @param finishedAt 终态时间
 */
public record ImportTaskVO(Long taskId, String kbId, String traceId, String filename, String title,
                           String status, String errorType, String errorMsg, int retryCount,
                           int chunkTotal, int chunkDone, Long docId, Long fileSize,
                           boolean dead, boolean success,
                           String createdAt, String updatedAt, String finishedAt) {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 实体 → 视图。 */
    public static ImportTaskVO from(KbImportTaskEntity e) {
        return new ImportTaskVO(
                e.getId(), e.getKbId(), e.getTraceId(), e.getFilename(), e.getTitle(),
                e.getStatus() == null ? null : e.getStatus().name(),
                e.getErrorType(), e.getErrorMsg(), e.getRetryCount(),
                e.getChunkTotal(), e.getChunkDone(), e.getDocId(), e.getFileSize(),
                e.getStatus() == com.rag.kb.entity.ImportTaskStatus.DEAD,
                e.getStatus() == com.rag.kb.entity.ImportTaskStatus.SUCCESS,
                e.getCreatedAt() == null ? null : FMT.format(e.getCreatedAt()),
                e.getUpdatedAt() == null ? null : FMT.format(e.getUpdatedAt()),
                e.getFinishedAt() == null ? null : FMT.format(e.getFinishedAt()));
    }
}
