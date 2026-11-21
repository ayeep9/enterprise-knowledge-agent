package com.rag.bridge.langchain4j.stream;

/**
 * ============================================================================
 * P15 底层推理取消句柄 StreamCancellation
 * ----------------------------------------------------------------------------
 * 由具体模型实现提供：Spring AI 侧对应 Reactor 订阅的 Disposable.dispose()，
 * LangChain4j 侧对应桥接适配器内部的订阅取消 + 回调闸门。
 * adapter 只持有该句柄，断连时调用 cancel()，实现「停止后台推理」。
 * ============================================================================
 */
public interface StreamCancellation {

    /**
     * 取消底层订阅（幂等）。
     */
    void cancel();

    /**
     * 是否已取消。
     *
     * @return true=已取消
     */
    boolean cancelled();
}
