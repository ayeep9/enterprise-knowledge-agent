package com.rag.kb.mq.consumer;

import com.rag.kb.config.ImportProperties;
import com.rag.kb.pipeline.ImportResult;
import com.rag.kb.pipeline.ImportTaskProcessor;
import com.rag.kb.mq.ImportTaskMessage;
import com.rag.kb.mq.KbImportMqConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * 导入消息消费者 ImportDocumentConsumer（P17）
 * ----------------------------------------------------------------------------
 * 消费主队列 → 调用 ImportTaskProcessor 完成一次尝试；
 *   结果 RETRY → 投递重试队列（消息级 expiration=退避毫秒，到期回主队列）；
 *   结果 DEAD  → 投递死信队列（仅留档，任务状态以 DB 为准，可人工重推）；
 *   结果 SUCCESS/FAILED/SKIPPED → 不再投递。
 * 处理中抛出的 Throwable 由监听容器 nack 并按其死信参数进 DLQ（defaultRequeueRejected=false）。
 * ============================================================================
 */
@Component
@ConditionalOnProperty(name = "ai.kb.import.mq-enabled", havingValue = "true", matchIfMissing = true)
public class ImportDocumentConsumer {

    private static final Logger log = LoggerFactory.getLogger(ImportDocumentConsumer.class);

    private final ImportTaskProcessor processor;

    private final ImportProperties props;

    private final RabbitTemplate rabbitTemplate;

    /**
     * Spring 构造注入。
     *
     * @param processor     任务处理器
     * @param props         导入配置
     * @param rabbitTemplate 导入专用 MQ 模板（按名注入，避免与 P20 缓存失效模板混淆）
     */
    public ImportDocumentConsumer(ImportTaskProcessor processor, ImportProperties props,
                                  @Qualifier("kbImportRabbitTemplate") RabbitTemplate rabbitTemplate) {
        this.processor = processor;
        this.props = props;
        this.rabbitTemplate = rabbitTemplate;
    }

    /**
     * 消费导入任务消息。
     *
     * @param message 任务消息
     */
    @RabbitListener(queues = KbImportMqConstants.MAIN_QUEUE,
            containerFactory = "kbImportListenerContainerFactory",
            autoStartup = "${ai.kb.import.listener-auto-startup:true}")
    public void onMessage(ImportTaskMessage message) {
        if (message == null) {
            log.warn("[KbImport] 收到空消息，忽略");
            return;
        }
        if (!props.isEnabled()) {
            log.warn("[KbImport] 导入开关已关闭，消息留待重新入队 taskId={}", message.taskId());
            return;
        }
        log.info("[KbImport] 消费任务 taskId={} attempt={} file={}",
                message.taskId(), message.attempt(), message.filename());
        ImportResult result = processor.handle(message);
        switch (result.outcome()) {
            case RETRY -> sendRetry(message, result.backoffMs());
            case DEAD -> sendDead(message, result.errorType());
            default -> log.debug("[KbImport] taskId={} 处理结束 outcome={}", message.taskId(), result.outcome());
        }
    }

    /** 投递重试队列（消息 TTL 到期后自动回到主队列）。 */
    private void sendRetry(ImportTaskMessage message, long backoffMs) {
        long ttl = Math.max(1L, backoffMs);
        rabbitTemplate.convertAndSend(KbImportMqConstants.RETRY_EXCHANGE, KbImportMqConstants.RETRY_ROUTING_KEY,
                message.nextAttempt(), m -> {
                    m.getMessageProperties().setExpiration(String.valueOf(ttl));
                    m.getMessageProperties().setContentType("application/json");
                    return m;
                });
        log.info("[KbImport] 已投递重试队列 taskId={} attempt={} ttl={}ms",
                message.taskId(), message.attempt() + 1, ttl);
    }

    /** 投递死信队列（保留消息，便于排障/人工重推）。 */
    private void sendDead(ImportTaskMessage message, String errorType) {
        rabbitTemplate.convertAndSend(KbImportMqConstants.DLX, KbImportMqConstants.DEAD_ROUTING_KEY, message, m -> {
            m.getMessageProperties().setContentType("application/json");
            m.getMessageProperties().setHeader("x-error-type", errorType);
            return m;
        });
        log.warn("[KbImport] 已投递死信队列 taskId={} errorType={}", message.taskId(), errorType);
    }
}
