package com.rag.kb.retrieval.cache;

/**
 * ============================================================================
 * 检索缓存 MQ 拓扑常量 RetrievalCacheMqConstants（P20）
 * ----------------------------------------------------------------------------
 * 与 P17 导入队列共用连接工厂/管理端（kbConnectionFactory / kbRabbitAdmin），
 * 但使用独立的 exchange/queue，避免缓存失效消息与导入任务互相阻塞：
 *   rag.kb.cache.invalid.exchange → rag.kb.cache.invalid.queue（routing cache.invalid）
 * ============================================================================
 */
public final class RetrievalCacheMqConstants {

    /** 失效事件交换机。 */
    public static final String EXCHANGE = "rag.kb.cache.invalid.exchange";

    /** 失效事件队列。 */
    public static final String QUEUE = "rag.kb.cache.invalid.queue";

    /** 路由键。 */
    public static final String ROUTING_KEY = "cache.invalid";

    /** 工具类禁止实例化。 */
    private RetrievalCacheMqConstants() {
    }
}
