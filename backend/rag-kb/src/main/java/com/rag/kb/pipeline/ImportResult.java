package com.rag.kb.pipeline;

/**
 * ============================================================================
 * 单次任务处理结果 ImportResult（P17）
 * ----------------------------------------------------------------------------
 * 处理器只汇报结果，MQ 动作由消费者执行（重试消息/死信消息），
 * 便于在 MQ 关闭（同步降级）时复用同一处理器。
 * ============================================================================
 *
 * @param outcome   结果类型
 * @param backoffMs 重试等待毫秒（仅 RETRY 有意义）
 * @param errorType 异常分类（仅失败类有意义）
 */
public record ImportResult(ImportOutcome outcome, long backoffMs, String errorType) {

    /** 成功。 */
    public static ImportResult success() {
        return new ImportResult(ImportOutcome.SUCCESS, 0L, null);
    }

    /** 跳过（任务不存在/已终态）。 */
    public static ImportResult skipped() {
        return new ImportResult(ImportOutcome.SKIPPED, 0L, null);
    }

    /** 排重试。 */
    public static ImportResult retry(long backoffMs, String errorType) {
        return new ImportResult(ImportOutcome.RETRY, backoffMs, errorType);
    }

    /** 进死信。 */
    public static ImportResult dead(String errorType) {
        return new ImportResult(ImportOutcome.DEAD, 0L, errorType);
    }

    /** 直接失败。 */
    public static ImportResult failed(String errorType) {
        return new ImportResult(ImportOutcome.FAILED, 0L, errorType);
    }

    /** 处理结果类型。 */
    public enum ImportOutcome {
        /** 全链路成功。 */
        SUCCESS,
        /** 需要重试。 */
        RETRY,
        /** 转入死信。 */
        DEAD,
        /** 不可重试失败。 */
        FAILED,
        /** 跳过。 */
        SKIPPED
    }
}
