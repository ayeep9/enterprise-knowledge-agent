package com.rag.agent.toolkit.session;

/**
 * 会话越权异常（P13）：非归属用户读写他人会话时抛出，Controller 映射 403。
 */
public class SessionAccessDeniedException extends RuntimeException {

    /**
     * 构造异常。
     *
     * @param message 描述
     */
    public SessionAccessDeniedException(String message) {
        super(message);
    }
}
