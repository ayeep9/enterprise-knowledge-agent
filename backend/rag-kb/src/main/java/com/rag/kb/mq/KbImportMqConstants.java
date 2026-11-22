package com.rag.kb.mq;

/**
 * ============================================================================
 * 导入 MQ 拓扑常量 KbImportMqConstants（P17）
 * ----------------------------------------------------------------------------
 * 主链路：import.exchange → import.queue（消费失败由监听容器 nack 进死信）
 * 重试：retry.exchange → retry.queue（队列无 TTL，按消息 expiration 延迟，
 *       到期 dead-letter 回主队列）——避免 TTL 固化在队列参数导致改配置需删队列。
 * 死信：dlx → dlq（消息保留，人工重推以 DB 任务为准）。
 * ============================================================================
 */
public final class KbImportMqConstants {

    /** 主交换机。 */
    public static final String EXCHANGE = "rag.kb.import.exchange";
    /** 主队列。 */
    public static final String MAIN_QUEUE = "rag.kb.import.queue";
    /** 主路由键。 */
    public static final String MAIN_ROUTING_KEY = "rag.kb.import";

    /** 重试交换机。 */
    public static final String RETRY_EXCHANGE = "rag.kb.import.retry.exchange";
    /** 重试队列（消息级 TTL + 到期回主队列）。 */
    public static final String RETRY_QUEUE = "rag.kb.import.retry.queue";
    /** 重试路由键。 */
    public static final String RETRY_ROUTING_KEY = "rag.kb.import.retry";

    /** 死信交换机。 */
    public static final String DLX = "rag.kb.import.dlx";
    /** 死信队列。 */
    public static final String DLQ = "rag.kb.import.dlq";
    /** 死信路由键。 */
    public static final String DEAD_ROUTING_KEY = "rag.kb.import.dead";

    /** 工具类禁止实例化。 */
    private KbImportMqConstants() {
    }
}
