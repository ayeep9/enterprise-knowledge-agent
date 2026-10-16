package com.rag.agent.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.annotation.EnableRabbit;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.retry.backoff.FixedBackOffPolicy;
import org.springframework.retry.support.RetryTemplate;

/**
 * ============================================================================
 * RabbitMQ 条件配置 RabbitMqConfig（P4c：仅 rag.approval.executor=mq 时生效）
 * ----------------------------------------------------------------------------
 * 全局已在 application.yml 排除 RabbitAutoConfiguration——此处手动提供全部 MQ Bean：
 *   CachingConnectionFactory / RabbitTemplate / RabbitAdmin / 交换机与队列 / 监听容器工厂。
 * async（默认）模式本类整体不加载，零 MQ Bean、零连接尝试。
 *
 * 拓扑：
 *   exchange rag.approval.exchange (direct) --routingKey approval.execute--> queue rag.approval.queue
 *   主队列声明死信参数 x-dead-letter-exchange=rag.approval.dlx (direct)
 *     --routingKey approval.dlq--> queue rag.approval.dlq（失败超限后路由到此，仅留痕，本期不自动重放）。
 *
 * 演示代码（Demo）：单实例 + 普通队列 + fixed retry；
 * 生产推荐写法（Prod）：多节点用 quorum queue（高可用、避免镜像队列已弃用）、
 *   持久化 + publisher confirm/return、死信重放走人工或补偿任务。
 */
@Slf4j
@Configuration
@EnableRabbit
@ConditionalOnProperty(prefix = "rag.approval", name = "executor", havingValue = "mq")
public class RabbitMqConfig {

    /** AMQP broker 地址（mq 模式连宿主映射端口；容器内则用服务名 rag-rabbitmq） */
    @Value("${spring.rabbitmq.host:localhost}")
    private String host;

    @Value("${spring.rabbitmq.port:5672}")
    private int port;

    @Value("${spring.rabbitmq.username:ragmq}")
    private String username;

    @Value("${spring.rabbitmq.password:ragmq2026}")
    private String password;

    /** 监听容器是否自启动（测试置 false 避免真实连接 broker） */
    @Value("${rag.approval.mq.listener-auto-startup:true}")
    private boolean listenerAutoStartup;

    // ---- 拓扑常量（与 MqApprovalTaskDispatcher / ApprovalMqConsumer 一致） ----
    public static final String EXCHANGE = "rag.approval.exchange";
    public static final String QUEUE = "rag.approval.queue";
    public static final String ROUTING_KEY = "approval.execute";
    public static final String DLX = "rag.approval.dlx";
    public static final String DLQ = "rag.approval.dlq";
    public static final String DLQ_ROUTING_KEY = "approval.dlq";

    /**
     * 连接工厂（手动创建，不走自动装配）。
     *
     * @return CachingConnectionFactory
     */
    @Bean
    public CachingConnectionFactory ragConnectionFactory() {
        CachingConnectionFactory cf = new CachingConnectionFactory(host);
        cf.setPort(port);
        cf.setUsername(username);
        cf.setPassword(password);
        log.info("[RabbitMqConfig] 连接工厂就绪 {}:{}（user={}）", host, port, username);
        return cf;
    }

    /**
     * RabbitAdmin：启动时声明交换机/队列/绑定。
     *
     * @param cf 连接工厂
     * @return RabbitAdmin
     */
    @Bean
    public RabbitAdmin ragRabbitAdmin(CachingConnectionFactory cf) {
        return new RabbitAdmin(cf);
    }

    /**
     * JSON 消息转换器。
     *
     * @return Jackson2JsonMessageConverter
     */
    @Bean
    public MessageConverter ragMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }

    /**
     * RabbitTemplate：消息默认 PERSISTENT（队列 durable + 模板默认投递持久化，broker 重启不丢）。
     *
     * @param cf        连接工厂
     * @param converter JSON 转换器
     * @return RabbitTemplate
     */
    @Bean
    public RabbitTemplate ragRabbitTemplate(CachingConnectionFactory cf, MessageConverter converter) {
        RabbitTemplate t = new RabbitTemplate(cf);
        t.setMessageConverter(converter);
        return t;
    }

    /** 主交换机（durable）。 */
    @Bean
    public DirectExchange ragExchange() {
        return new DirectExchange(EXCHANGE, true, false);
    }

    /** 死信交换机（durable）。 */
    @Bean
    public DirectExchange ragDlx() {
        return new DirectExchange(DLX, true, false);
    }

    /** 主队列（durable，绑定 DLX；消费重试耗尽后路由到 DLQ）。 */
    @Bean
    public Queue ragApprovalQueue() {
        return QueueBuilder.durable(QUEUE)
                .withArgument("x-dead-letter-exchange", DLX)
                .withArgument("x-dead-letter-routing-key", DLQ_ROUTING_KEY)
                .build();
    }

    /** 死信队列（durable，仅留痕；本期不自动重放）。 */
    @Bean
    public Queue ragDlq() {
        return QueueBuilder.durable(DLQ).build();
    }

    /** 主队列绑定主交换机。 */
    @Bean
    public Binding ragBinding(Queue ragApprovalQueue, DirectExchange ragExchange) {
        return BindingBuilder.bind(ragApprovalQueue).to(ragExchange).with(ROUTING_KEY);
    }

    /** 死信队列绑定 DLX。 */
    @Bean
    public Binding ragDlqBinding(Queue ragDlq, DirectExchange ragDlx) {
        return BindingBuilder.bind(ragDlq).to(ragDlx).with(DLQ_ROUTING_KEY);
    }

    /**
     * 监听容器工厂：有限重试 + 固定退避，重试耗尽后拒绝进 DLX/DLQ 留痕。
     * ------------------------------------------------------------------------
     * 语义分层（关键，避免把业务异常误投 DLQ）：
     *   - 业务异常（工具执行失败 / 上下文丢失 APPROVAL_CONTEXT_LOST）已由
     *     ApprovalExecutionService.execute() 收敛为 DB 终态（FAILED）后正常 return、消费者 ack，
     *     **不会走到这里**，也不进 DLQ（by-design，审批结果落库即可）。
     *   - 只有「基础设施/转换级」异常才会逃逸到容器：Redis/DB 不可用导致 load 抛错、
     *     消息体反序列化失败（毒消息）。
     * 因此显式 defaultRequeueRejected=false：上述逃逸异常经 maxAttempts=3 退避重试后仍失败，
     *   一律 nack(requeue=false) → 按主队列 x-dead-letter-* 路由进 DLQ 留痕，
     *   **杜绝无限 requeue 死循环**。
     *
     * @param cf 连接工厂
     * @param converter JSON 转换器
     * @return SimpleRabbitListenerContainerFactory
     */
    @Bean
    public SimpleRabbitListenerContainerFactory ragListenerContainerFactory(
            CachingConnectionFactory cf, MessageConverter converter) {
        SimpleRabbitListenerContainerFactory f = new SimpleRabbitListenerContainerFactory();
        f.setConnectionFactory(cf);
        f.setMessageConverter(converter);
        f.setAutoStartup(listenerAutoStartup);
        f.setPrefetchCount(1);
        // ★ 拒绝重入：逃逸异常不 requeue，配合主队列 DLX 参数进 DLQ 留痕（防无限 requeue）
        f.setDefaultRequeueRejected(false);
        // maxAttempts=3：首次 + 2 次退避重试（瞬态基础设施错误）。
        // ★ 关键：默认 stateless 重试耗尽后是「静默丢弃(dropped on recovery)」，不进 DLQ；
        //   改用 RejectAndDontRequeueRecoverer —— 耗尽后抛异常，由容器 nack(requeue=false)，
        //   按主队列 x-dead-letter-* 路由进 DLQ 留痕（毒消息/基础设施异常的最终归宿）。
        f.setAdviceChain(org.springframework.amqp.rabbit.config.RetryInterceptorBuilder
                .stateless().maxAttempts(3).backOffOptions(1000L, 1.0, 2000L)
                .recoverer(new org.springframework.amqp.rabbit.retry.RejectAndDontRequeueRecoverer())
                .build());
        log.info("[RabbitMqConfig] 监听容器工厂就绪 autoStartup={}, defaultRequeueRejected=false",
                listenerAutoStartup);
        return f;
    }

    /**
     * DLQ 专用监听容器工厂：无重试、用 SimpleMessageConverter（纯字节/String，不做 JSON 解析）。
     * ----------------------------------------------------------------------------
     * 为何单独一个：死信里可能是「根本无法反序列化的毒消息」。若 DLQ 复用主队列的
     *   Jackson2JsonMessageConverter，反序列化失败会让 onDlq 抛错、重试耗尽后被丢弃，
     *   反而丢了死信留痕。SimpleMessageConverter 不解析 JSON，任何正文都能被原样读出来。
     * 且 DLQ 只留痕不重放，无需重试（失败也直接 ack，避免毒消息在 DLQ 里循环）。
     *
     * @param cf 连接工厂
     * @return SimpleRabbitListenerContainerFactory
     */
    @Bean
    public SimpleRabbitListenerContainerFactory dlqListenerContainerFactory(CachingConnectionFactory cf) {
        SimpleRabbitListenerContainerFactory f = new SimpleRabbitListenerContainerFactory();
        f.setConnectionFactory(cf);
        // SimpleMessageConverter：消息体按 String/byte[] 透传，不做 JSON 反序列化，毒消息也能留痕
        f.setMessageConverter(new org.springframework.amqp.support.converter.SimpleMessageConverter());
        f.setAutoStartup(listenerAutoStartup);
        f.setPrefetchCount(1);
        f.setDefaultRequeueRejected(false); // DLQ 不重入，失败直接 ack（无下游 DLX）
        return f;
    }
}
