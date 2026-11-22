package com.rag.kb.mq;

/**
 * ============================================================================
 * 导入任务消息 ImportTaskMessage（P17）
 * ----------------------------------------------------------------------------
 * 只携带定位信息（taskId 为主键），解析/分片/向量化所需的文件名、对象名、
 * 归属用户一律以 DB 任务行为准，避免消息体成为第二事实源。
 * ============================================================================
 *
 * @param taskId   任务 ID
 * @param kbId     知识库空间
 * @param traceId  链路 ID
 * @param attempt  第几次尝试（0=首次）
 * @param filename 原始文件名（仅日志/排障用）
 */
public record ImportTaskMessage(long taskId, String kbId, String traceId, int attempt, String filename) {

    /** 下一次尝试的消息。 */
    public ImportTaskMessage nextAttempt() {
        return new ImportTaskMessage(taskId, kbId, traceId, attempt + 1, filename);
    }
}
