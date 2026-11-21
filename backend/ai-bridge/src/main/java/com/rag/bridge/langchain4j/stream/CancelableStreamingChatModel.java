package com.rag.bridge.langchain4j.stream;

import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;

/**
 * ============================================================================
 * P15 可取消流式模型 CancelableStreamingChatModel
 * ----------------------------------------------------------------------------
 * LangChain4j 原生 StreamingChatModel.doChat 返回 void，业务侧拿不到取消句柄。
 * 本接口是**追加能力**（不替换原生接口）：实现方在发起流式请求时返回
 * StreamCancellation，断开连接时由 SSE 层调用 cancel() 释放底层模型请求。
 *
 * 未实现本接口的模型：SSE 层退化为「回调闸门」取消（不再向前端推送、
 * 忽略后续回调），并在日志中标注 unsupported，便于逐步接入。
 * ============================================================================
 */
public interface CancelableStreamingChatModel extends StreamingChatModel {

    /**
     * 发起可取消的流式请求。
     *
     * @param request 请求
     * @param handler LangChain4j 回调
     * @return 取消句柄（永不为 null）
     */
    StreamCancellation doChatCancelable(ChatRequest request, StreamingChatResponseHandler handler);
}
