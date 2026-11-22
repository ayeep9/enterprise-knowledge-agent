package com.rag.kb.retrieval.cache.consumer;

import com.rag.kb.retrieval.cache.RetrievalCacheMqConstants;
import com.rag.kb.retrieval.cache.event.CacheInvalidationPublisher;
import com.rag.kb.retrieval.cache.event.RetrievalCacheInvalidEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;

/**
 * ============================================================================
 * 缓存失效消费者 CacheInvalidConsumer（P20 门禁②）
 * ----------------------------------------------------------------------------
 * 独立队列 rag.kb.cache.invalid.queue：导入/删除主链路只负责「发一条消息」，
 * 失效动作（L1 内存清理 + L2 Redis DEL）在此异步完成，不阻塞业务线程。
 *
 * 容错：重复消息幂等（删除不存在的 key 返回 0）；异常只记录不重回队列
 * （容器工厂 setDefaultRequeueRejected(false)），避免坏消息打转。
 * ============================================================================
 */
@Slf4j
public class CacheInvalidConsumer {

    private final CacheInvalidationPublisher publisher;

    /**
     * 构造注入。
     *
     * @param publisher 失效发布器（复用其 apply 与计数）
     */
    public CacheInvalidConsumer(CacheInvalidationPublisher publisher) {
        this.publisher = publisher;
    }

    /**
     * 处理失效事件。
     *
     * @param event 失效事件
     */
    @RabbitListener(queues = RetrievalCacheMqConstants.QUEUE, containerFactory = "kbCacheListenerContainerFactory")
    public void onMessage(RetrievalCacheInvalidEvent event) {
        if (event == null) {
            return;
        }
        try {
            publisher.apply(event, "mq");
            publisher.markConsumed();
        } catch (Exception e) {
            log.warn("[RetrievalCache] 失效消息处理失败（已丢弃，不重回队列） scope={} docId={} err={}",
                    event.scope(), event.docId(), e.getMessage());
        }
    }
}
