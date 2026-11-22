package com.rag.kb.pipeline;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;

/**
 * ============================================================================
 * 导入异常分类器 ImportExceptionClassifier（P17）
 * ----------------------------------------------------------------------------
 * 可重试：模型超时/限流、Milvus/MinIO/Embedding 临时不可用、网络 IO 异常
 *         （含其包装异常，穿透 cause 判定）；
 * 不可重试：显式 {@link ImportNonRetryableException}（格式非法/文件损坏/解析为空）、
 *           BizException 的文件/解析/参数类错误、IllegalArgumentException。
 * ============================================================================
 */
public class ImportExceptionClassifier {

    /**
     * 是否可重试。
     *
     * @param error 异常
     * @return true=进重试队列
     */
    public boolean retryable(Throwable error) {
        // 关键：不可重试标记可能包在可重试异常外层（如 ImportNonRetryableException 持有 IOException cause），
        // 因此必须扫描整条 cause 链，任一层命中不可重试即判定不可重试（门禁②：文件损坏/格式非法直接 FAILED）。
        Throwable t = error;
        int depth = 0;
        while (t != null && depth++ < 16) {
            if (t instanceof ImportNonRetryableException) {
                return false;
            }
            if (t instanceof BizException biz) {
                ErrorCode code = biz.getErrorCode();
                if (code == ErrorCode.DOC_PARSE_FAILED
                        || code == ErrorCode.BAD_REQUEST
                        || code == ErrorCode.FILE_EMPTY
                        || code == ErrorCode.FILE_TYPE_NOT_ALLOWED
                        || code == ErrorCode.FILE_TYPE_MISMATCH
                        || code == ErrorCode.FILE_TOO_LARGE) {
                    return false;
                }
            }
            t = t.getCause() == t ? null : t.getCause();
        }
        return !(root(error) instanceof IllegalArgumentException);
    }

    /**
     * 异常分类（写入 error_type，≤64）。
     *
     * @param error 异常
     * @return 分类名
     */
    public String errorType(Throwable error) {
        ImportNonRetryableException marked = findNonRetryable(error);
        if (marked != null) {
            return marked.getErrorType();
        }
        Throwable t = root(error);
        if (t instanceof BizException biz) {
            return "BIZ_" + biz.getErrorCode().getCode();
        }
        String name = t.getClass().getSimpleName();
        return name.length() <= 64 ? name : name.substring(0, 64);
    }

    /**
     * 失败原因（截断到 1000 字符）。
     *
     * @param error 异常
     * @return 原因文本
     */
    public String describe(Throwable error) {
        Throwable t = root(error);
        String msg = t.getMessage();
        if (msg == null || msg.isBlank()) {
            msg = t.getClass().getName();
        }
        return msg.length() <= 1000 ? msg : msg.substring(0, 1000);
    }

    /** 沿 cause 链找不可重试标记（由内向外第一层）。 */
    private ImportNonRetryableException findNonRetryable(Throwable error) {
        Throwable t = error;
        int depth = 0;
        while (t != null && depth++ < 16) {
            if (t instanceof ImportNonRetryableException e) {
                return e;
            }
            t = t.getCause() == t ? null : t.getCause();
        }
        return null;
    }

    /** 取最内层非空 cause。 */
    private Throwable root(Throwable error) {
        Throwable t = error;
        int depth = 0;
        while (t.getCause() != null && t.getCause() != t && depth++ < 8) {
            t = t.getCause();
        }
        return t;
    }
}
