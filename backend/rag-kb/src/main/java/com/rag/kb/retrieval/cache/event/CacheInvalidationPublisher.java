package com.rag.kb.retrieval.cache.event;

import com.rag.kb.config.RetrievalCacheProperties;
import com.rag.kb.retrieval.cache.RetrievalCacheDecorator;
import com.rag.kb.retrieval.cache.RetrievalCacheMqConstants;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.ObjectProvider;

import java.util.concurrent.atomic.AtomicLong;

/**
 * ============================================================================
 * 缓存失效发布器 CacheInvalidationPublisher（P20 门禁②⑤）
 * ----------------------------------------------------------------------------
 * 三种路径，按可用性自动降级：
 *   1. mq-enabled=true 且 RabbitTemplate 可用 → 发 MQ，由
 *      {@link com.rag.kb.retrieval.cache.consumer.CacheInvalidConsumer} 异步清理
 *      （多实例各自清本地 L1，并共享清理 L2）；
 *   2. mq-enabled=false → 直接同步本地失效（单实例语义正确，便于灰度与排障）；
 *   3. MQ 发送失败 → 不抛错，回落同步失效并累计 mqFailures（缓存失效失败绝不影响导入/删除）。
 *
 * 统计字段对外暴露，便于 /status 与门禁断言。
 * ============================================================================
 */
@Slf4j
public class CacheInvalidationPublisher {

    private final RetrievalCacheProperties properties;

    private final RetrievalCacheDecorator decorator;

    private final ObjectProvider<RabbitTemplate> rabbitTemplate;

    private final AtomicLong published = new AtomicLong();

    private final AtomicLong mqFailures = new AtomicLong();

    private final AtomicLong syncFallbacks = new AtomicLong();

    private final AtomicLong consumed = new AtomicLong();

    /**
     * 构造注入。
     *
     * @param properties     缓存配置（mqEnabled 热开关）
     * @param decorator      缓存装饰器（同步失效回退）
     * @param rabbitTemplate 缓存失效专用模板（可缺省：MQ 未启用）
     */
    public CacheInvalidationPublisher(RetrievalCacheProperties properties,
                                      RetrievalCacheDecorator decorator,
                                      ObjectProvider<RabbitTemplate> rabbitTemplate) {
        this.properties = properties;
        this.decorator = decorator;
        this.rabbitTemplate = rabbitTemplate;
    }

    /**
     * 发布文档级失效。
     *
     * @param scope  空间 ID
     * @param docId  文档 ID
     * @param reason 原因
     * @param source 来源
     */
    public void publishDoc(String scope, long docId, String reason, String source) {
        publish(RetrievalCacheInvalidEvent.doc(scope, docId, reason, source));
    }

    /**
     * 发布空间级失效。
     *
     * @param scope  空间 ID
     * @param reason 原因
     * @param source 来源
     */
    public void publishScope(String scope, String reason, String source) {
        publish(RetrievalCacheInvalidEvent.space(scope, reason, source));
    }

    /**
     * 发布事件（MQ 优先，失败/关闭则同步）。
     *
     * @param event 失效事件
     */
    public void publish(RetrievalCacheInvalidEvent event) {
        if (event == null || !properties.isEnabled()) {
            return;
        }
        if (!properties.isMqEnabled()) {
            apply(event, "sync");
            syncFallbacks.incrementAndGet();
            return;
        }
        RabbitTemplate template = rabbitTemplate.getIfAvailable();
        if (template == null) {
            apply(event, "sync-no-template");
            syncFallbacks.incrementAndGet();
            return;
        }
        try {
            template.convertAndSend(RetrievalCacheMqConstants.EXCHANGE, RetrievalCacheMqConstants.ROUTING_KEY, event);
            published.incrementAndGet();
            log.info("[RetrievalCache] 失效事件已入队 scope={} docId={} reason={} source={}",
                    event.scope(), event.docId(), event.reason(), event.source());
        } catch (Exception e) {
            mqFailures.incrementAndGet();
            log.warn("[RetrievalCache] 失效事件入队失败，回落同步失效 scope={} docId={} err={}",
                    event.scope(), event.docId(), e.getMessage());
            apply(event, "sync-after-mq-failure");
        }
    }

    /**
     * 执行失效（消费者与同步路径共用）。
     *
     * @param event  事件
     * @param origin 执行来源（日志用）
     */
    public void apply(RetrievalCacheInvalidEvent event, String origin) {
        if (event == null || event.scope() == null || event.scope().isBlank()) {
            return;
        }
        if (event.scopeWide()) {
            decorator.evictScope(event.scope());
        } else {
            decorator.evictDoc(event.scope(), event.docId());
        }
        log.info("[RetrievalCache] 失效执行 origin={} scope={} docId={} reason={}",
                origin, event.scope(), event.docId(), event.reason());
    }

    /** 已入队事件数。 */
    public long published() {
        return published.get();
    }

    /** MQ 发送失败次数。 */
    public long mqFailures() {
        return mqFailures.get();
    }

    /** 同步回退次数。 */
    public long syncFallbacks() {
        return syncFallbacks.get();
    }

    /** 消费者已处理事件数（消费者调用 {@link #markConsumed()} 累加）。 */
    public long consumed() {
        return consumed.get();
    }

    /** 消费者累加处理计数。 */
    public void markConsumed() {
        consumed.incrementAndGet();
    }
}
