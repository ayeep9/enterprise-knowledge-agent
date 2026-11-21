package com.rag.bridge.langchain4j.bridge;

import com.rag.bridge.langchain4j.config.BridgeProperties;
import dev.langchain4j.exception.InvalidRequestException;
import dev.langchain4j.exception.LangChain4jException;
import dev.langchain4j.exception.RetriableException;
import dev.langchain4j.exception.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * ============================================================================
 * P10 桥接层异常翻译（Spring AI 异常 → LangChain4j 可识别异常）
 * ----------------------------------------------------------------------------
 * 硬约束：不吞错、保留原始上下文。
 *   - 已经是被本翻译器包装过的 LangChain4jException → 原样返回（避免二次包装）；
 *   - 超时 / TransientAiException（可重试）→ RetriableException / TimeoutException；
 *   - NonTransientAiException / 参数非法 → InvalidRequestException（不重试）；
 *   - 其他 → LangChain4jException，并保留 cause。
 *
 * ai.bridge.exception.passthrough=false 时：消息体脱敏（不含上游原始 error body），
 * 只保留异常类型；cause 仍然挂在链上供日志排障，不影响“不吞错”。
 * ============================================================================
 */
public class BridgeExceptionTranslator {

    private static final Logger log = LoggerFactory.getLogger(BridgeExceptionTranslator.class);

    private final BridgeProperties properties;

    public BridgeExceptionTranslator(BridgeProperties properties) {
        this.properties = properties;
    }

    /**
     * 包装上游异常；返回的异常总是 LangChain4j 体系，调用方可安全捕获。
     */
    public RuntimeException translate(Throwable error) {
        if (error instanceof LangChain4jException langChain4jException) {
            return langChain4jException;
        }
        Throwable source = error == null ? new IllegalStateException("未知模型异常") : error;
        String message = message(source);
        boolean passthrough = properties.getException().isPassthrough();
        Throwable cause = passthrough ? source : null;

        RuntimeException translated;
        if (isTimeout(source)) {
            translated = new TimeoutException("[SpringAI→LangChain4j] 模型调用超时: " + message, cause);
        } else if (isNonTransient(source)) {
            translated = new InvalidRequestException("[SpringAI→LangChain4j] 模型请求被拒绝（不可重试）: " + message, cause);
        } else if (isTransient(source)) {
            translated = new RetriableException("[SpringAI→LangChain4j] 模型调用暂时失败（可重试）: " + message, cause);
        } else {
            translated = new LangChain4jException("[SpringAI→LangChain4j] 模型调用失败: " + message, cause);
        }
        log.warn("[Bridge] 异常翻译 type={} -> {} cause={}", source.getClass().getName(),
                translated.getClass().getName(), source.toString());
        return translated;
    }

    private String message(Throwable error) {
        if (!properties.getException().isPassthrough()) {
            return "详细原因已按 ai.bridge.exception.passthrough=false 屏蔽";
        }
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    private boolean isTimeout(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof java.util.concurrent.TimeoutException
                    || current.getClass().getSimpleName().contains("Timeout")) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return false;
    }

    private boolean isNonTransient(Throwable error) {
        return hasType(error, "org.springframework.ai.retry.NonTransientAiException")
                || hasType(error, "org.springframework.web.client.HttpClientErrorException");
    }

    private boolean isTransient(Throwable error) {
        return hasType(error, "org.springframework.ai.retry.TransientAiException")
                || hasType(error, "org.springframework.web.client.HttpServerErrorException")
                || hasType(error, "java.net.ConnectException")
                || hasType(error, "java.io.IOException");
    }

    private boolean hasType(Throwable error, String className) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (className.equals(current.getClass().getName())) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return false;
    }
}
