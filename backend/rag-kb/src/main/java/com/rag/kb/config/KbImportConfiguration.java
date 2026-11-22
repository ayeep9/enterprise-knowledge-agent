package com.rag.kb.config;

import com.rag.kb.pipeline.ImportExceptionClassifier;
import com.rag.kb.recycle.aspect.KbDocPermissionAspect;
import com.rag.kb.recycle.audit.RecycleAuditPublisher;
import com.rag.kb.pipeline.ImportRetryPolicy;
import com.rag.kb.pipeline.aspect.KbImportPermissionAspect;
import com.rag.kb.pipeline.aspect.KbSpaceGuard;
import com.rag.common.repository.DocumentRepository;
import com.rag.kb.mq.KbImportMqConstants;
import com.rag.kb.repository.KbImportTaskRepository;
import com.rag.kb.space.rbac.KbRbacService;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.annotation.EnableRabbit;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.support.converter.DefaultJackson2JavaTypeMapper;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ============================================================================
 * 导入域装配 KbImportConfiguration（P17）
 * ----------------------------------------------------------------------------
 * 1) 分类器/重试策略/权限切面（切面单独 @Bean，避免与 @Component 双代理）；
 * 2) MQ 拓扑（仅 ai.kb.import.mq-enabled=true 时装配）：
 *      主：rag.kb.import.exchange → rag.kb.import.queue（失败进 DLX）
 *      重试：rag.kb.import.retry.exchange → rag.kb.import.retry.queue
 *            （消息 TTL 到期回主交换机；TTL 放消息属性，改退避无需删队列）
 *      死信：rag.kb.import.dlx → rag.kb.import.dlq
 * 网关全局排除 RabbitAutoConfiguration，故连接工厂/模板在此自建，
 * 并用 @Qualifier("kbConnectionFactory") 与审批 MQ（agent-service）隔离。
 * ============================================================================
 */
@Configuration
@EnableConfigurationProperties({ImportProperties.class, RecycleProperties.class})
public class KbImportConfiguration {

    /**
     * 导入异常分类器。
     *
     * @return 分类器
     */
    @Bean
    public ImportExceptionClassifier importExceptionClassifier() {
        return new ImportExceptionClassifier();
    }

    /**
     * 导入重试策略。
     *
     * @param props 导入配置
     * @return 策略
     */
    @Bean
    public ImportRetryPolicy importRetryPolicy(ImportProperties props) {
        return new ImportRetryPolicy(props);
    }

    /**
     * 导入权限切面。
     *
     * @param guard          空间守卫
     * @param taskRepository 任务仓库
     * @return 切面
     */
    @Bean
    public KbImportPermissionAspect kbImportPermissionAspect(KbSpaceGuard guard,
                                                             KbImportTaskRepository taskRepository,
                                                             KbRbacService rbac,
                                                             KbSpaceProperties spaceProperties) {
        return new KbImportPermissionAspect(guard, taskRepository, rbac, spaceProperties);
    }

    /**
     * 文档级权限切面（P18：回收站/快照/回滚按 docId 校验 owner/ADMIN 与空间归属）。
     *
     * @param documentRepository 文档仓库
     * @param guard              空间守卫
     * @param audit              回收站审计
     * @return 切面
     */
    @Bean
    public KbDocPermissionAspect kbDocPermissionAspect(DocumentRepository documentRepository,
                                                       KbSpaceGuard guard,
                                                       RecycleAuditPublisher audit,
                                                       KbRbacService rbac,
                                                       KbSpaceProperties spaceProperties) {
        return new KbDocPermissionAspect(documentRepository, guard, audit, rbac, spaceProperties);
    }

    /**
     * MQ 拓扑与监听容器装配（mq-enabled=true 生效）。
     */
    @Configuration
    @EnableRabbit
    @ConditionalOnProperty(name = "ai.kb.import.mq-enabled", havingValue = "true", matchIfMissing = true)
    public static class KbImportMqConfiguration {

        /**
         * 导入专用连接工厂（宿主映射端口由 spring.rabbitmq.* 提供）。
         *
         * @param host    主机
         * @param port    端口
         * @param username 用户名
         * @param password 密码
         * @param vhost   虚拟主机
         * @return 连接工厂
         */
        @Bean(name = "kbConnectionFactory")
        public ConnectionFactory kbConnectionFactory(
                @Value("${spring.rabbitmq.host:localhost}") String host,
                @Value("${spring.rabbitmq.port:5672}") int port,
                @Value("${spring.rabbitmq.username:guest}") String username,
                @Value("${spring.rabbitmq.password:guest}") String password,
                @Value("${spring.rabbitmq.virtual-host:/}") String vhost) {
            CachingConnectionFactory factory = new CachingConnectionFactory(host, port);
            factory.setUsername(username);
            factory.setPassword(password);
            factory.setVirtualHost(vhost);
            factory.setConnectionNameStrategy(cf -> "rag-kb-import");
            return factory;
        }

        /**
         * 主交换机。
         *
         * @return 交换机
         */
        @Bean
        public DirectExchange kbImportExchange() {
            return new DirectExchange(KbImportMqConstants.EXCHANGE, true, false);
        }

        /**
         * 主队列（失败自动进死信交换机）。
         *
         * @return 队列
         */
        @Bean
        public Queue kbImportQueue() {
            return QueueBuilder.durable(KbImportMqConstants.MAIN_QUEUE)
                    .deadLetterExchange(KbImportMqConstants.DLX)
                    .deadLetterRoutingKey(KbImportMqConstants.DEAD_ROUTING_KEY)
                    .build();
        }

        /**
         * 主队列绑定。
         *
         * @param kbImportQueue    主队列
         * @param kbImportExchange 主交换机
         * @return 绑定
         */
        @Bean
        public Binding kbImportBinding(Queue kbImportQueue, DirectExchange kbImportExchange) {
            return BindingBuilder.bind(kbImportQueue).to(kbImportExchange)
                    .with(KbImportMqConstants.MAIN_ROUTING_KEY);
        }

        /**
         * 重试交换机。
         *
         * @return 交换机
         */
        @Bean
        public DirectExchange kbImportRetryExchange() {
            return new DirectExchange(KbImportMqConstants.RETRY_EXCHANGE, true, false);
        }

        /**
         * 重试队列（消息 TTL 到期回主交换机）。
         *
         * @return 队列
         */
        @Bean
        public Queue kbImportRetryQueue() {
            return QueueBuilder.durable(KbImportMqConstants.RETRY_QUEUE)
                    .deadLetterExchange(KbImportMqConstants.EXCHANGE)
                    .deadLetterRoutingKey(KbImportMqConstants.MAIN_ROUTING_KEY)
                    .build();
        }

        /**
         * 重试队列绑定。
         *
         * @param kbImportRetryQueue    重试队列
         * @param kbImportRetryExchange 重试交换机
         * @return 绑定
         */
        @Bean
        public Binding kbImportRetryBinding(Queue kbImportRetryQueue, DirectExchange kbImportRetryExchange) {
            return BindingBuilder.bind(kbImportRetryQueue).to(kbImportRetryExchange)
                    .with(KbImportMqConstants.RETRY_ROUTING_KEY);
        }

        /**
         * 死信交换机。
         *
         * @return 交换机
         */
        @Bean
        public DirectExchange kbImportDlx() {
            return new DirectExchange(KbImportMqConstants.DLX, true, false);
        }

        /**
         * 死信队列。
         *
         * @return 队列
         */
        @Bean
        public Queue kbImportDlq() {
            return QueueBuilder.durable(KbImportMqConstants.DLQ).build();
        }

        /**
         * 死信队列绑定。
         *
         * @param kbImportDlq 死信队列
         * @param kbImportDlx 死信交换机
         * @return 绑定
         */
        @Bean
        public Binding kbImportDlqBinding(Queue kbImportDlq, DirectExchange kbImportDlx) {
            return BindingBuilder.bind(kbImportDlq).to(kbImportDlx)
                    .with(KbImportMqConstants.DEAD_ROUTING_KEY);
        }

        /**
         * JSON 消息转换器。
         *
         * @return 转换器
         */
        @Bean
        public Jackson2JsonMessageConverter kbImportMessageConverter() {
            Jackson2JsonMessageConverter converter = new Jackson2JsonMessageConverter();
            // 仅信任本项目导入消息包，避免反序列化任意类型
            if (converter.getJavaTypeMapper() instanceof DefaultJackson2JavaTypeMapper mapper) {
                mapper.setTrustedPackages("com.rag.kb.mq", "java.util", "java.lang");
            }
            return converter;
        }

        /**
         * 导入拓扑声明器（网关全局排除 RabbitAutoConfiguration，需显式声明交换机/队列/绑定）。
         *
         * @param connectionFactory 连接工厂
         * @return RabbitAdmin
         */
        @Bean
        public RabbitAdmin kbRabbitAdmin(@Qualifier("kbConnectionFactory") ConnectionFactory connectionFactory) {
            RabbitAdmin admin = new RabbitAdmin(connectionFactory);
            admin.setAutoStartup(true);
            return admin;
        }

        /**
         * 导入专用 RabbitTemplate。
         *
         * @param connectionFactory 连接工厂
         * @param converter         转换器
         * @return 模板
         */
        @Bean
        public RabbitTemplate kbImportRabbitTemplate(
                @Qualifier("kbConnectionFactory") ConnectionFactory connectionFactory,
                @Qualifier("kbImportMessageConverter") Jackson2JsonMessageConverter converter) {
            RabbitTemplate template = new RabbitTemplate(connectionFactory);
            template.setMessageConverter(converter);
            return template;
        }

        /**
         * 导入监听容器工厂：不重回队列（失败进 DLQ）、单消费者、手动 ack 由容器管理。
         *
         * @param connectionFactory 连接工厂
         * @param converter         转换器
         * @return 容器工厂
         */
        @Bean
        public SimpleRabbitListenerContainerFactory kbImportListenerContainerFactory(
                @Qualifier("kbConnectionFactory") ConnectionFactory connectionFactory,
                @Qualifier("kbImportMessageConverter") Jackson2JsonMessageConverter converter) {
            SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
            factory.setConnectionFactory(connectionFactory);
            factory.setMessageConverter(converter);
            factory.setDefaultRequeueRejected(false);
            factory.setConcurrentConsumers(1);
            factory.setMaxConcurrentConsumers(2);
            factory.setPrefetchCount(1);
            factory.setMissingQueuesFatal(false);
            return factory;
        }
    }
}
