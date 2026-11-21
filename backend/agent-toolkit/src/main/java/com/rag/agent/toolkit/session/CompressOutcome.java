package com.rag.agent.toolkit.session;

/**
 * 一次会话压缩的执行结果（P13，供接口与状态展示）。
 *
 * @param compressed    是否真的折叠了历史
 * @param foldedMessages 折叠条数
 * @param degraded      是否降级（压缩失败/消息不足）
 * @param error         降级原因
 * @param summaryChars  摘要字符数
 */
public record CompressOutcome(boolean compressed, int foldedMessages, boolean degraded, String error,
                              int summaryChars) {

    /**
     * 成功。
     *
     * @param folded 折叠条数
     * @param chars  摘要字符数
     * @return 结果
     */
    public static CompressOutcome ok(int folded, int chars) {
        return new CompressOutcome(true, folded, false, null, chars);
    }

    /**
     * 降级。
     *
     * @param error 原因
     * @return 结果
     */
    public static CompressOutcome degraded(String error) {
        return new CompressOutcome(false, 0, true, error, 0);
    }
}
