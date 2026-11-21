package com.rag.bridge.langchain4j.health;

import com.rag.bridge.langchain4j.config.BridgeProperties;
import com.rag.bridge.langchain4j.springai.OpenAiCompatibleUrlResolver;
import com.rag.common.error.AiErrorCodeEnum;
import com.rag.common.error.AiErrorCodeMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.ObjectProvider;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ============================================================================
 * P14 模型健康探针 BridgeModelHealthProbe
 * ----------------------------------------------------------------------------
 * 设计目标（门禁②）：
 *   1. 独立于业务问答链路：不经过 Agent / RAG / 会话，直接对底层 Spring AI ChatModel 发一次
 *      极小 prompt，探测「连通性 / 超时 / 鉴权 / 路径 / 限流」；
 *   2. 不阻塞主业务线程：探测任务提交到独立的单线程 daemon executor，调用方最多等待
 *      probe.timeout-ms；超时即 cancel，绝不无限挂起（P13 曾因无超时挂起 4 分钟）；
 *   3. 失败返回统一异常码（AiErrorCodeEnum），状态接口/监控面板按 code 告警；
 *   4. 开关 ai.bridge.probe.enabled=false 时不发起任何模型调用，返回 disabled（code=6202）。
 *
 * 注意：模型 Bean 通过 ObjectProvider 每次解析，@RefreshScope 重建后探针自动使用新 baseUrl/参数。
 * ============================================================================
 */
public class BridgeModelHealthProbe implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(BridgeModelHealthProbe.class);

    /** 最小超时（毫秒）。 */
    private static final long MIN_TIMEOUT_MS = 100L;

    /** 最大超时（毫秒）。 */
    private static final long MAX_TIMEOUT_MS = 60_000L;

    private final ObjectProvider<ChatModel> chatModelProvider;
    private final BridgeProperties properties;
    private final OpenAiCompatibleUrlResolver urlResolver = new OpenAiCompatibleUrlResolver();
    private final ExecutorService executor;
    private final AtomicLong totalProbes = new AtomicLong();
    private final AtomicLong upProbes = new AtomicLong();
    private final AtomicLong downProbes = new AtomicLong();
    private volatile String lastError;

    /**
     * 构造探针。
     *
     * @param chatModelProvider Spring AI ChatModel（懒解析，支持 @RefreshScope 重建）
     * @param properties        桥接配置
     */
    public BridgeModelHealthProbe(ObjectProvider<ChatModel> chatModelProvider, BridgeProperties properties) {
        this.chatModelProvider = chatModelProvider;
        this.properties = properties;
        this.executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "bridge-model-probe");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** 使用配置的超时探测。 */
    public ModelProbeResult probe() {
        return probe(-1L);
    }

    /**
     * 探测底层模型。
     *
     * @param overrideTimeoutMs 本次覆盖超时（&lt;=0 用配置值；自动 clamp 100–60000ms）
     * @return 探测结果（永不抛异常）
     */
    public ModelProbeResult probe(long overrideTimeoutMs) {
        long timeoutMs = clamp(overrideTimeoutMs > 0 ? overrideTimeoutMs : properties.getProbe().getTimeoutMs());
        BridgeProperties.Model model = properties.getModel();
        OpenAiCompatibleUrlResolver.ResolvedUrl resolved;
        try {
            resolved = urlResolver.resolve(model.getBaseUrl(), properties.getUrlCompat().isEnabled());
        } catch (RuntimeException error) {
            return down(AiErrorCodeEnum.PARAM_INVALID, error.getMessage(), 0L, timeoutMs, model, null, error.toString());
        }

        if (!properties.getProbe().isEnabled()) {
            return new ModelProbeResult(false, false, "disabled",
                    AiErrorCodeEnum.BRIDGE_PROBE_DISABLED.getCode(),
                    AiErrorCodeEnum.BRIDGE_PROBE_DISABLED.getType(),
                    AiErrorCodeEnum.BRIDGE_PROBE_DISABLED.getCategory(),
                    AiErrorCodeEnum.BRIDGE_PROBE_DISABLED.getMessage(),
                    false, "INFO", 0L, timeoutMs, model.getName(), model.getBaseUrl(),
                    resolved.baseUrl(), resolved.completionsPath(), resolved.completionsUrl(),
                    now(), totalProbes.get(), upProbes.get(), downProbes.get(), lastError);
        }

        totalProbes.incrementAndGet();
        ChatModel chatModel = chatModelProvider.getIfAvailable();
        if (chatModel == null) {
            return down(AiErrorCodeEnum.MODEL_UNAVAILABLE, "Spring AI ChatModel 未装配", 0L,
                    timeoutMs, model, resolved, "ChatModel bean is missing");
        }

        long start = System.nanoTime();
        Future<String> future = executor.submit(() -> {
            org.springframework.ai.chat.model.ChatResponse response =
                    chatModel.call(new Prompt(properties.getProbe().getPrompt()));
            if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
                return "";
            }
            String text = response.getResult().getOutput().getText();
            return text == null ? "" : text;
        });

        try {
            String answer = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            long latency = elapsedMs(start);
            upProbes.incrementAndGet();
            String echo = truncate(answer, properties.getProbe().getMaxEchoChars());
            log.info("[BridgeProbe] up model={} finalUrl={} timeout={}ms latency={}ms answer={}",
                    model.getName(), resolved.completionsUrl(), timeoutMs, latency, echo);
            return new ModelProbeResult(true, true, "up", 0, "OK", "MODEL",
                    "模型响应正常: " + echo, false, "INFO", latency, timeoutMs,
                    model.getName(), model.getBaseUrl(), resolved.baseUrl(), resolved.completionsPath(),
                    resolved.completionsUrl(), now(), totalProbes.get(), upProbes.get(), downProbes.get(), lastError);
        } catch (TimeoutException timeout) {
            future.cancel(true);
            long latency = elapsedMs(start);
            downProbes.incrementAndGet();
            String detail = "探测超时(" + timeoutMs + "ms)，已取消本次探测（不影响业务线程）";
            lastError = detail;
            log.warn("[BridgeProbe] down code={} type={} timeout={}ms finalUrl={} detail={}",
                    AiErrorCodeEnum.MODEL_TIMEOUT.getCode(), AiErrorCodeEnum.MODEL_TIMEOUT.getType(),
                    timeoutMs, resolved.completionsUrl(), detail);
            return new ModelProbeResult(true, false, "down",
                    AiErrorCodeEnum.MODEL_TIMEOUT.getCode(), AiErrorCodeEnum.MODEL_TIMEOUT.getType(),
                    AiErrorCodeEnum.MODEL_TIMEOUT.getCategory(), detail, true, "WARN",
                    latency, timeoutMs, model.getName(), model.getBaseUrl(), resolved.baseUrl(),
                    resolved.completionsPath(), resolved.completionsUrl(), now(),
                    totalProbes.get(), upProbes.get(), downProbes.get(), lastError);
        } catch (ExecutionException execution) {
            long latency = elapsedMs(start);
            Throwable cause = execution.getCause() == null ? execution : execution.getCause();
            AiErrorCodeEnum code = AiErrorCodeMapper.classify(cause);
            return down(code, safeMessage(cause), latency, timeoutMs, model, resolved, cause.toString());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return down(AiErrorCodeEnum.MODEL_TIMEOUT, "探测被中断", elapsedMs(start), timeoutMs, model, resolved,
                    "interrupted");
        }
    }

    /** 关闭探测线程（daemon，随进程退出；显式 @Bean destroyMethod 调用）。 */
    @Override
    public void close() {
        executor.shutdownNow();
    }

    private ModelProbeResult down(AiErrorCodeEnum code, String message, long latencyMs, long timeoutMs,
                                  BridgeProperties.Model model, OpenAiCompatibleUrlResolver.ResolvedUrl resolved,
                                  String error) {
        if (totalProbes.get() == 0) {
            totalProbes.incrementAndGet();
        }
        downProbes.incrementAndGet();
        lastError = message;
        log.warn("[BridgeProbe] down code={} type={} latency={}ms detail={}",
                code.getCode(), code.getType(), latencyMs, message);
        return new ModelProbeResult(true, false, "down", code.getCode(), code.getType(), code.getCategory(),
                message, code.isRetryable(), code.getAlertLevel(), latencyMs, timeoutMs,
                model == null ? null : model.getName(),
                model == null ? null : model.getBaseUrl(),
                resolved == null ? null : resolved.baseUrl(),
                resolved == null ? null : resolved.completionsPath(),
                resolved == null ? null : resolved.completionsUrl(),
                now(), totalProbes.get(), upProbes.get(), downProbes.get(), error);
    }

    private long clamp(long timeoutMs) {
        return Math.max(MIN_TIMEOUT_MS, Math.min(MAX_TIMEOUT_MS, timeoutMs));
    }

    private long elapsedMs(long startNanos) {
        return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }

    private String now() {
        return OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    private String truncate(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        String singleLine = text.replace('\n', ' ').replace('\r', ' ').trim();
        int limit = Math.max(16, maxChars);
        return singleLine.length() <= limit ? singleLine : singleLine.substring(0, limit) + "...";
    }

    private String safeMessage(Throwable error) {
        if (error == null) {
            return "未知异常";
        }
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getName() : message;
    }
}
