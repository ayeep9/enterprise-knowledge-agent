package com.rag.agent.toolkit.session;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * ============================================================================
 * 记忆压缩器 MemoryCompressor（P13）
 * ----------------------------------------------------------------------------
 * 复用 P10 桥接层 {@link ChatModel}（不新增模型接入、不绕过 SpringAI）：
 *   - 把「历史对话」拼成带角色标签的转录文本，要求模型输出不超过 summaryMaxChars
 *     的中文摘要，保留关键事实/结论/用户偏好/待办，禁止编造；
 *   - 单条消息截断到 400 字符，控制 Prompt 体积；
 *   - 任何异常（模型不可用 / 超时 / 空输出）都返回 {@link CompressResult#fail}
 *     而不抛出：压缩是可选增强，绝不阻断主对话（门禁③降级）。
 * ============================================================================
 */
public class MemoryCompressor {

    private static final Logger log = LoggerFactory.getLogger(MemoryCompressor.class);

    /** 单条消息进入 Prompt 的最大字符数。 */
    private static final int MAX_MESSAGE_CHARS = 400;

    private final ObjectProvider<ChatModel> models;

    private final ObjectProvider<Executor> executors;

    /**
     * 构造压缩器（无超时保护，单测用）。
     *
     * @param models 桥接模型提供者（可空：无模型时压缩必然失败并降级）
     */
    public MemoryCompressor(ObjectProvider<ChatModel> models) {
        this(models, null);
    }

    /**
     * 构造压缩器。
     *
     * @param models    桥接模型提供者（可空）
     * @param executors 超时保护线程池（复用 approvalExecutor，可空 = 同步调用）
     */
    public MemoryCompressor(ObjectProvider<ChatModel> models, ObjectProvider<Executor> executors) {
        this.models = models;
        this.executors = executors;
    }

    /**
     * 压缩历史对话。
     *
     * @param history        待折叠消息（不含保留的最近消息）
     * @param summaryMaxChars 摘要长度上限
     * @return 压缩结果（永不抛出）
     */
    public CompressResult compress(List<ChatMessage> history, int summaryMaxChars) {
        return compress(history, summaryMaxChars, 0);
    }

    /**
     * 压缩历史对话（带超时保护）。
     *
     * <p>模型不可用时 Spring AI 默认重试退避可能持续数分钟；压缩是可选增强，
     * 必须在 compressTimeoutMs 内降级，绝不阻塞主对话（门禁③）。</p>
     *
     * @param history         待折叠消息
     * @param summaryMaxChars 摘要长度上限
     * @param timeoutMs       超时毫秒（<=0 或无线程池 = 同步不限时）
     * @return 压缩结果（永不抛出）
     */
    public CompressResult compress(List<ChatMessage> history, int summaryMaxChars, int timeoutMs) {
        long start = System.nanoTime();
        int count = history == null ? 0 : history.size();
        if (count == 0) {
            return CompressResult.fail("没有可压缩的历史消息", 0, elapsed(start));
        }
        ChatModel model = models == null ? null : models.getIfAvailable();
        if (model == null) {
            return CompressResult.fail("桥接 ChatModel 不可用（模型未就绪）", count, elapsed(start));
        }
        Executor executor = executors == null ? null : executors.getIfAvailable();
        if (executor == null || timeoutMs <= 0) {
            return callModel(model, history, summaryMaxChars, count, start);
        }
        FutureTask<CompressResult> future =
                new FutureTask<>(() -> callModel(model, history, summaryMaxChars, count, start));
        executor.execute(future);
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            future.cancel(true);
            log.warn("[SessionCompress] 压缩超时（{}ms）已降级为不压缩（不阻断对话） 输入={}条", timeoutMs, count);
            return CompressResult.fail("压缩超时(" + timeoutMs + "ms)，已降级为不压缩", count, elapsed(start));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            return CompressResult.fail("压缩被中断，已降级为不压缩", count, elapsed(start));
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            log.warn("[SessionCompress] 压缩线程异常（降级为不压缩） err={}: {}", cause.getClass().getSimpleName(),
                    cause.getMessage());
            return CompressResult.fail(cause.getClass().getSimpleName() + ": " + cause.getMessage(), count,
                    elapsed(start));
        }
    }

    /**
     * 真正调用桥接模型（异常一律转 fail，不抛出）。
     */
    private CompressResult callModel(ChatModel model, List<ChatMessage> history, int summaryMaxChars, int count,
                                     long start) {
        try {
            String prompt = buildPrompt(history, summaryMaxChars);
            String summary = model.chat(prompt);
            if (summary == null || summary.isBlank()) {
                return CompressResult.fail("模型返回空摘要", count, elapsed(start));
            }
            String trimmed = summary.trim();
            if (trimmed.length() > summaryMaxChars) {
                trimmed = trimmed.substring(0, summaryMaxChars);
            }
            log.info("[SessionCompress] 压缩完成 输入={}条 摘要={}字 耗时={}ms", count, trimmed.length(),
                    elapsed(start));
            return CompressResult.ok(trimmed, count, elapsed(start));
        } catch (Throwable t) {
            log.warn("[SessionCompress] 压缩失败（降级为不压缩） err={}: {}", t.getClass().getSimpleName(),
                    t.getMessage());
            return CompressResult.fail(t.getClass().getSimpleName() + ": " + t.getMessage(), count, elapsed(start));
        }
    }

    /**
     * 构造压缩 Prompt。
     *
     * @param history         历史消息
     * @param summaryMaxChars 摘要上限
     * @return Prompt
     */
    String buildPrompt(List<ChatMessage> history, int summaryMaxChars) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("你是企业知识库助手的会话记忆压缩器。请把下面的历史对话压缩成一段不超过 ")
                .append(summaryMaxChars)
                .append(" 字的中文摘要，保留：用户身份与偏好、已确认的事实与结论、关键数据、")
                .append("未完成的待办与约束。禁止编造未出现的信息，不要输出对话原文，不要解释过程，只输出摘要正文。\n\n=== 历史对话 ===\n");
        for (ChatMessage message : history) {
            sb.append('[').append(label(message)).append("] ").append(text(message)).append('\n');
        }
        return sb.toString();
    }

    private static String label(ChatMessage message) {
        if (message instanceof UserMessage) {
            return "用户";
        }
        if (message instanceof AiMessage) {
            return "助手";
        }
        if (message instanceof SystemMessage) {
            return "系统";
        }
        if (message instanceof ToolExecutionResultMessage) {
            return "工具";
        }
        return message == null || message.type() == null ? "未知" : message.type().name();
    }

    private static String text(ChatMessage message) {
        String raw = null;
        if (message instanceof UserMessage user) {
            raw = user.singleText();
        } else if (message instanceof AiMessage ai) {
            raw = ai.text();
        } else if (message instanceof SystemMessage system) {
            raw = system.text();
        } else if (message instanceof ToolExecutionResultMessage tool) {
            raw = tool.text();
        }
        if (raw == null) {
            return "";
        }
        String oneLine = raw.replace('\n', ' ').trim();
        return oneLine.length() <= MAX_MESSAGE_CHARS ? oneLine : oneLine.substring(0, MAX_MESSAGE_CHARS) + "…";
    }

    private static long elapsed(long startNanos) {
        return Math.max(0, (System.nanoTime() - startNanos) / 1_000_000L);
    }
}