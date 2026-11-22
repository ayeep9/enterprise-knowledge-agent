package com.rag.kb.retrieval.cache;

import com.rag.kb.config.RetrievalCacheProperties;
import com.rag.kb.retrieval.cache.event.CacheInvalidationPublisher;
import com.rag.kb.retrieval.cache.event.RetrievalCacheInvalidEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.ObjectProvider;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 失效事件发布单测（约束 5：MQ 异步优先，失败/关闭回落同步）。
 */
class CacheInvalidationPublisherTest {

    private RetrievalCacheProperties properties;

    private RetrievalCacheDecorator decorator;

    @SuppressWarnings("unchecked")
    private ObjectProvider<RabbitTemplate> templateProvider;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        properties = new RetrievalCacheProperties();
        decorator = mock(RetrievalCacheDecorator.class);
        templateProvider = mock(ObjectProvider.class);
    }

    private CacheInvalidationPublisher publisher() {
        return new CacheInvalidationPublisher(properties, decorator, templateProvider);
    }

    @Test
    @DisplayName("mq-enabled=false：本地同步失效并计数")
    void syncWhenMqDisabled() {
        properties.setMqEnabled(false);
        CacheInvalidationPublisher p = publisher();
        p.publishDoc("kb-a", 11L, "DOC_RECYCLED", "recycle");
        verify(decorator).evictDoc("kb-a", 11L);
        org.junit.jupiter.api.Assertions.assertEquals(1, p.syncFallbacks());
        org.junit.jupiter.api.Assertions.assertEquals(0, p.published());
    }

    @Test
    @DisplayName("MQ 未装配模板：回落同步失效")
    void syncWhenNoTemplate() {
        when(templateProvider.getIfAvailable()).thenReturn(null);
        CacheInvalidationPublisher p = publisher();
        p.publishDoc("kb-a", 11L, "DOC_PURGED", "recycle");
        verify(decorator).evictDoc("kb-a", 11L);
        org.junit.jupiter.api.Assertions.assertEquals(1, p.syncFallbacks());
    }

    @Test
    @DisplayName("MQ 正常：只入队，不本地失效（由消费者执行）")
    void mqPublishOnly() {
        RabbitTemplate template = mock(RabbitTemplate.class);
        when(templateProvider.getIfAvailable()).thenReturn(template);
        CacheInvalidationPublisher p = publisher();
        p.publishDoc("kb-a", 11L, "IMPORT_SUCCESS", "kb-import");
        verify(template).convertAndSend(eq("rag.kb.cache.invalid.exchange"),
                eq("cache.invalid"), any(RetrievalCacheInvalidEvent.class));
        verify(decorator, never()).evictDoc(anyString(), anyLong());
        org.junit.jupiter.api.Assertions.assertEquals(1, p.published());
    }

    @Test
    @DisplayName("MQ 发送异常：计数失败并回落同步失效（不丢失效）")
    void mqFailureFallsBack() {
        RabbitTemplate template = mock(RabbitTemplate.class);
        doThrow(new IllegalArgumentException("broker down"))
                .when(template).convertAndSend(anyString(), anyString(), any(Object.class));
        when(templateProvider.getIfAvailable()).thenReturn(template);
        CacheInvalidationPublisher p = publisher();
        p.publishDoc("kb-a", 11L, "DOC_OVERWRITE", "recycle");
        verify(decorator).evictDoc("kb-a", 11L);
        org.junit.jupiter.api.Assertions.assertEquals(1, p.mqFailures());
    }

    @Test
    @DisplayName("空间级事件走 evictScope；总开关关闭时不产生任何动作")
    void scopeEventAndDisabled() {
        properties.setMqEnabled(false);
        CacheInvalidationPublisher p = publisher();
        p.publishScope("kb-a", "SPACE_DISABLED", "kb-space");
        verify(decorator).evictScope("kb-a");

        properties.setEnabled(false);
        CacheInvalidationPublisher off = publisher();
        off.publishDoc("kb-a", 11L, "DOC_PURGED", "recycle");
        verify(decorator, never()).evictDoc("kb-a", 11L);
        org.junit.jupiter.api.Assertions.assertEquals(0, off.syncFallbacks());
    }

    @Test
    @DisplayName("消费者执行路径 apply() 不依赖 MQ（消息体直接驱动失效）")
    void applyFromConsumer() {
        CacheInvalidationPublisher p = publisher();
        p.apply(RetrievalCacheInvalidEvent.doc("kb-a", 22L, "DOC_ROLLBACK", "mq"), "mq");
        verify(decorator).evictDoc("kb-a", 22L);
        p.markConsumed();
        org.junit.jupiter.api.Assertions.assertEquals(1, p.consumed());
    }
}
