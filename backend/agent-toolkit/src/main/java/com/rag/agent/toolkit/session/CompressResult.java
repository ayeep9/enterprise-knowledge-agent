package com.rag.agent.toolkit.session;

/**
 * 记忆压缩结果（P13）。
 *
 * @param success       是否成功
 * @param summary       摘要文本（成功时非空）
 * @param error         失败原因（成功为 null）
 * @param inputMessages 参与压缩的消息条数
 * @param elapsedMs     耗时（毫秒）
 */
public record CompressResult(boolean success, String summary, String error, int inputMessages,
                             long elapsedMs) {

    /**
     * 成功。
     *
     * @param summary       摘要
     * @param inputMessages 输入条数
     * @param elapsedMs     耗时
     * @return 结果
     */
    public static CompressResult ok(String summary, int inputMessages, long elapsedMs) {
        return new CompressResult(true, summary, null, inputMessages, elapsedMs);
    }

    /**
     * 失败（不抛异常，由调用方降级）。
     *
     * @param error         原因
     * @param inputMessages 输入条数
     * @param elapsedMs     耗时
     * @return 结果
     */
    public static CompressResult fail(String error, int inputMessages, long elapsedMs) {
        return new CompressResult(false, null, error, inputMessages, elapsedMs);
    }
}
