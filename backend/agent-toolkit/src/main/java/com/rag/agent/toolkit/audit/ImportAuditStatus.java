package com.rag.agent.toolkit.audit;

/**
 * ============================================================================
 * 导入审计事件 ImportAuditStatus（P17，复用 agent_tool_audit 表）
 * ----------------------------------------------------------------------------
 * 一次导入任务在关键节点各写一行审计：tool_name 固定 kb-import，
 * error_type 记录本枚举名（成功事件也记录，便于按阶段检索），
 * trace_id/taskId/kbId 经 input_summary 关联（门禁⑦）。
 * ============================================================================
 */
public enum ImportAuditStatus {

    /** 源文件已存 MinIO 并完成入队。 */
    UPLOADED(true),
    /** 开始解析。 */
    PARSING(true),
    /** 分片完成。 */
    CHUNKED(true),
    /** 向量化完成、准备/已写入 Milvus+BM25。 */
    EMBEDDED(true),
    /** 全链路成功。 */
    SUCCESS(true),
    /** 可重试失败，已排入重试队列。 */
    RETRY(false),
    /** 死信任务人工重推。 */
    RETRY_REPUSH(false),
    /** 重试耗尽，转入死信。 */
    DEAD(false),
    /** 不可重试失败。 */
    FAILED(false),
    /** 越权访问被切面拦截。 */
    DENIED(false);

    private final boolean ok;

    ImportAuditStatus(boolean ok) {
        this.ok = ok;
    }

    /** 是否成功类事件。 */
    public boolean ok() {
        return ok;
    }
}
