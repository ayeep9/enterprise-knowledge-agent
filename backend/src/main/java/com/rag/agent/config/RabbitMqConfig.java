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
     * 监听容器工厂：有限重试 + 固定退避（瞬态错误最多 3 次尝试，间隔 1s）。
     * 重试耗尽仍失败 → 容器 nack(requeue=false) → 消息按队列 DLX 路由进 DLQ 留痕。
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
        RetryTemplate retry = new RetryTemplate();
        FixedBackOffPolicy backOff = new FixedBackOffPolicy();
        backOff.setBackOffPeriod(1000L);
        retry.setBackOffPolicy(backOff);
        // maxAttempts=3：首次 + 2 次重试；耗尽后走 DLX
        f.setAdviceChain(org.springframework.amqp.rabbit.config.RetryInterceptorBuilder
                .stateless().maxAttempts(3).backOffOptions(1000L, 1.0, 2000L).build());
        log.info("[RabbitMqConfig] 监听容器工厂就绪 autoStartup={}", listenerAutoStartup);
        return f;
    }
}
