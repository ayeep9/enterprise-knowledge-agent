package com.rag.kb.config;

import com.rag.common.repository.DocumentRepository;
import com.rag.kb.retrieval.cache.ChunkContentHydrator;
import com.rag.kb.retrieval.cache.RetrievalCacheAspect;
import com.rag.kb.retrieval.cache.RetrievalCacheDecorator;
import com.rag.kb.retrieval.cache.RetrievalCacheKeyGenerator;
import com.rag.kb.retrieval.cache.RetrievalCacheMqConstants;
import com.rag.kb.retrieval.cache.consumer.CacheInvalidConsumer;
import com.rag.kb.retrieval.cache.event.CacheInvalidationPublisher;
import com.rag.kb.retrieval.cache.impl.CaffeineLocalCache;
import com.rag.kb.retrieval.cache.impl.RedisDistributedCache;
import com.rag.kb.retrieval.cache.metric.RetrievalCacheMetrics;
import com.rag.kb.retrieval.cache.preheat.RetrievalPreheatService;
import com.rag.kb.retrieval.cache.store.CacheStringStore;
import com.rag.kb.retrieval.cache.store.InMemoryCacheStringStore;
import com.rag.kb.retrieval.cache.store.RedisStringStore;
import com.rag.rag.retrieve.HybridRetriever;
import com.rag.rag.retrieve.RetrievalSettings;
import com.rag.rag.retrieve.experiment.ExperimentMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.DefaultJackson2JavaTypeMapper;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;

/**
 * ============================================================================
 * 检索缓存装配 RetrievalCacheConfiguration（P20）
 * ----------------------------------------------------------------------------
 * 装配原则：
 *   1. **不加 @ConditionalOnProperty(enabled)**：开关必须 Nacos 热生效，
 *      因此 Bean 常驻、由 {@link RetrievalCacheDecorator} 在调用时判开关绕过；
 *   2. 全部 Bean 用 @ConditionalOnMissingBean，单测可直接 new 或替换替身；
 *   3. 切面只在此以 @Bean 装配（不在类上 @Component），避免双代理导致缓存写两次；
 *   4. 存储缺省策略：有 StringRedisTemplate → Redis；没有 → 进程内 Map（功能可用，
 *      仅失去多实例共享，启动不被 Redis 阻断）。
 * ============================================================================
 */
@Slf4j
@Configuration
@EnableConfigurationProperties(RetrievalCacheProperties.class)
public class RetrievalCacheConfiguration {

    /**
     * 缓存字符串存储（Redis 优先，缺省内存兜底）。
     *
     * @param redisTemplate 项目共享 StringRedisTemplate（可缺省）
     * @return 存储实现
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean(CacheStringStore.class)
    public CacheStringStore retrievalCacheStringStore(ObjectProvider<StringRedisTemplate> redisTemplate) {
        StringRedisTemplate template = redisTemplate.getIfAvailable();
        if (template != null) {
            log.info("[RetrievalCache] L2 存储 = Redis（复用 StringRedisTemplate）");
            return new RedisStringStore(template);
        }
        log.warn("[RetrievalCache] 未找到 StringRedisTemplate，L2 降级为进程内存储（多实例不共享）");
        return new InMemoryCacheStringStore();
    }

    /**
     * L1 本地缓存。
     *
     * @param properties   配置
     * @param keyGenerator key 生成器
     * @return L1
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public CaffeineLocalCache retrievalCaffeineLocalCache(RetrievalCacheProperties properties,
                                                          RetrievalCacheKeyGenerator keyGenerator) {
        return new CaffeineLocalCache(properties, keyGenerator);
    }

    /**
     * L2 分布式缓存。
     *
     * @param properties   配置
     * @param keyGenerator key 生成器
     * @param store        字符串存储
     * @return L2
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public RedisDistributedCache retrievalRedisDistributedCache(RetrievalCacheProperties properties,
                                                                RetrievalCacheKeyGenerator keyGenerator,
                                                                CacheStringStore store) {
        return new RedisDistributedCache(properties, keyGenerator, store);
    }

    /**
     * 指标。
     *
     * @param properties 配置
     * @param registry   Micrometer 注册表（可缺省）
     * @return 指标
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public RetrievalCacheMetrics retrievalCacheMetrics(RetrievalCacheProperties properties,
                                                       ObjectProvider<MeterRegistry> registry) {
        return new RetrievalCacheMetrics(properties, registry);
    }

    /**
     * 缓存装饰器。
     *
     * @param properties         配置
     * @param keyGenerator       key 生成器
     * @param l1                 L1
     * @param l2                 L2
     * @param hydrator           水合器
     * @param metrics            指标
     * @param documentRepository 文档仓库
     * @param settings           检索参数
     * @param experimentMetrics  P22 实验指标（可缺省）
     * @return 装饰器
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public RetrievalCacheDecorator retrievalCacheDecorator(RetrievalCacheProperties properties,
                                                           RetrievalCacheKeyGenerator keyGenerator,
                                                           CaffeineLocalCache l1,
                                                           RedisDistributedCache l2,
                                                           ChunkContentHydrator hydrator,
                                                           RetrievalCacheMetrics metrics,
                                                           DocumentRepository documentRepository,
                                                           RetrievalSettings settings,
                                                           ObjectProvider<ExperimentMetrics> experimentMetrics) {
        RetrievalCacheDecorator decorator = new RetrievalCacheDecorator(properties, keyGenerator, l1, l2,
                hydrator, metrics, documentRepository, settings);
        // P22：命中/未命中按实验组计数（Bean 缺失时保持 null，装饰器内 no-op）
        decorator.setExperimentMetrics(experimentMetrics.getIfAvailable());
        return decorator;
    }

    /**
     * 缓存切面（唯一装配点）。
     *
     * @param decorator 装饰器
     * @return 切面
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public RetrievalCacheAspect retrievalCacheAspect(RetrievalCacheDecorator decorator) {
        return new RetrievalCacheAspect(decorator);
    }

    /**
     * 失效发布器。
     *
     * @param properties     配置
     * @param decorator      装饰器
     * @param rabbitTemplate 缓存失效模板（MQ 未启用时缺省）
     * @return 发布器
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public CacheInvalidationPublisher cacheInvalidationPublisher(
            RetrievalCacheProperties properties,
            RetrievalCacheDecorator decorator,
            @Qualifier("kbCacheRabbitTemplate") ObjectProvider<RabbitTemplate> rabbitTemplate) {
        return new CacheInvalidationPublisher(properties, decorator, rabbitTemplate);
    }

    /**
     * 预热服务。
     *
     * @param properties   配置
     * @param retriever    真实检索
     * @param repository   文档仓库
     * @param store        状态存储
     * @param executors    Spring 异步执行器（优先复用项目既有 approvalExecutor，避免新增线程池）
     * @return 预热服务
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public RetrievalPreheatService retrievalPreheatService(RetrievalCacheProperties properties,
                                                           HybridRetriever retriever,
                                                           DocumentRepository repository,
                                                           CacheStringStore store,
                                                           RetrievalCacheMetrics metrics,
                                                           @Qualifier("approvalExecutor")
                                                           ObjectProvider<AsyncTaskExecutor> executors) {
        return new RetrievalPreheatService(properties, retriever, repository, store, metrics, executors);
    }

    /**
     * 缓存失效 MQ 拓扑（独立交换机/队列，复用导入连接工厂）。
     */
    @Configuration
    // name 为数组时表示「全部属性都必须等于 havingValue」：缓存失效 MQ 需要导入
    // 连接工厂（kbConnectionFactory）存在，故与 ai.kb.import.mq-enabled 联动，
    // 避免只关导入 MQ 时此处 @Qualifier 取不到连接工厂导致启动失败。
    @ConditionalOnProperty(name = {"ai.kb.retrieval.cache.mq-enabled", "ai.kb.import.mq-enabled"},
            havingValue = "true", matchIfMissing = true)
    public static class RetrievalCacheMqConfiguration {

        /** 失效交换机。 */
        @Bean
        public DirectExchange kbCacheInvalidExchange() {
            return new DirectExchange(RetrievalCacheMqConstants.EXCHANGE, true, false);
        }

        /** 失效队列。 */
        @Bean
        public Queue kbCacheInvalidQueue() {
            return QueueBuilder.durable(RetrievalCacheMqConstants.QUEUE).build();
        }

        /**
         * 绑定。
         *
         * @param kbCacheInvalidQueue    队列
         * @param kbCacheInvalidExchange 交换机
         * @return 绑定
         */
        @Bean
        public Binding kbCacheInvalidBinding(Queue kbCacheInvalidQueue,
                                             DirectExchange kbCacheInvalidExchange) {
            return BindingBuilder.bind(kbCacheInvalidQueue).to(kbCacheInvalidExchange)
                    .with(RetrievalCacheMqConstants.ROUTING_KEY);
        }

        /**
         * 失效消息转换器（只信任缓存事件包）。
         *
         * @return 转换器
         */
        @Bean
        public Jackson2JsonMessageConverter kbCacheMessageConverter() {
            Jackson2JsonMessageConverter converter = new Jackson2JsonMessageConverter();
            if (converter.getJavaTypeMapper() instanceof DefaultJackson2JavaTypeMapper mapper) {
                mapper.setTrustedPackages("com.rag.kb.retrieval.cache.event", "java.util", "java.lang");
            }
            return converter;
        }

        /**
         * 失效事件模板。
         *
         * @param connectionFactory 导入连接工厂
         * @param converter         转换器
         * @return 模板
         */
        @Bean
        public RabbitTemplate kbCacheRabbitTemplate(
                @Qualifier("kbConnectionFactory") ConnectionFactory connectionFactory,
                @Qualifier("kbCacheMessageConverter") Jackson2JsonMessageConverter converter) {
            RabbitTemplate template = new RabbitTemplate(connectionFactory);
            template.setMessageConverter(converter);
            return template;
        }

        /**
         * 失效监听容器工厂。
         *
         * @param connectionFactory 导入连接工厂
         * @param converter         转换器
         * @return 容器工厂
         */
        @Bean
        public SimpleRabbitListenerContainerFactory kbCacheListenerContainerFactory(
                @Qualifier("kbConnectionFactory") ConnectionFactory connectionFactory,
                @Qualifier("kbCacheMessageConverter") Jackson2JsonMessageConverter converter) {
            SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
            factory.setConnectionFactory(connectionFactory);
            factory.setMessageConverter(converter);
            factory.setDefaultRequeueRejected(false);
            factory.setConcurrentConsumers(1);
            factory.setMaxConcurrentConsumers(2);
            factory.setPrefetchCount(8);
            factory.setMissingQueuesFatal(false);
            return factory;
        }

        /**
         * 失效消费者（@RabbitListener 由此 Bean 承载）。
         *
         * @param publisher 发布器
         * @return 消费者
         */
        @Bean
        public CacheInvalidConsumer cacheInvalidConsumer(CacheInvalidationPublisher publisher) {
            return new CacheInvalidConsumer(publisher);
        }
    }

    /**
     * 便于诊断：暴露当前装配的 Bean 名（启动日志）。
     *
     * @return 说明
     */
    @Bean
    public String retrievalCacheBootstrapNote() {
        log.info("[RetrievalCache] 装配完成：装饰器切 HybridRetriever#retrieve，L1=Caffeine，L2=Redis，"
                + "失效=MQ(rag.kb.cache.invalid.*)，开关 ai.kb.retrieval.cache.enabled（Nacos 热生效）");
        return "retrieval-cache-ready";
    }

    /**
     * 占位以避免 IDE 未使用告警（预热服务按需注入）。
     *
     * @param services 预热服务列表
     * @return 数量
     */
    static int count(List<RetrievalPreheatService> services) {
        return services == null ? 0 : services.size();
    }
}
