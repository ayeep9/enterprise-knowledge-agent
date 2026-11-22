package com.rag.kb.pipeline;

/**
 * ============================================================================
 * 知识库越权异常 KbAccessDeniedException（P17）
 * ----------------------------------------------------------------------------
 * 由权限切面/查询服务抛出，经 KbImportExceptionHandler 映射为 HTTP 403
 * （门禁④要求切面拦截返回 403，而不是 200 + 业务码）。
 * ============================================================================
 */
public class KbAccessDeniedException extends RuntimeException {

    /**
     * 构造。
     *
     * @param message 原因
     */
    public KbAccessDeniedException(String message) {
        super(message);
    }
}
