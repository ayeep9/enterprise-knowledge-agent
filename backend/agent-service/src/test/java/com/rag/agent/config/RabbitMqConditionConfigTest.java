package com.rag.agent.config;

import com.rag.agent.config.RabbitMqConfig;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P4c：RabbitMqConfig 条件装配测试——验证双模式零/全 MQ Bean。
 * 不依赖真实 broker：async 模式根本不加载 MQ 配置；mq 模式下监听容器 autoStartup=false，
 * CachingConnectionFactory 懒连接（构造不连网），故测试无需真实 RabbitMQ。
 */
class RabbitMqConditionConfigTest {

    /** 仅加载 RabbitMqConfig（其余业务 Bean 与本条件测试无关） */
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of())
            .withUserConfiguration(RabbitMqConfig.class);

    /**
     * 默认（async / 缺省）模式：RabbitMqConfig 整体不加载，
     * 容器内零 ConnectionFactory / RabbitTemplate / 监听容器 Bean，绝不尝试连 MQ。
     */
    @Test
    void asyncMode_loadsNoMqBeans() {
        runner.run(ctx -> {
            assertThat(ctx).doesNotHaveBean(CachingConnectionFactory.class);
            assertThat(ctx).doesNotHaveBean(RabbitTemplate.class);
            assertThat(ctx).doesNotHaveBean(SimpleMessageListenerContainer.class);
        });
    }

    /**
     * executor=mq 模式：RabbitMqConfig 条件命中，连接工厂/模板/管理员/队列 Bean 全部就绪。
     * 监听容器 autoStartup=false，不发起真实连接。
     */
    @Test
    void mqMode_loadsAllMqBeans() {
        runner.withPropertyValues("rag.approval.executor=mq",
                        "rag.approval.mq.listener-auto-startup=false")
                .run(ctx -> {
                    assertThat(ctx).hasBean("ragConnectionFactory");
                    assertThat(ctx).hasBean("ragRabbitTemplate");
                    assertThat(ctx).hasBean("ragRabbitAdmin");
                    assertThat(ctx).hasBean("ragApprovalQueue");
                    assertThat(ctx).hasBean("ragDlq");
                    assertThat(ctx).hasBean("ragExchange");
                    assertThat(ctx).hasBean("ragDlx");
                    assertThat(ctx).hasBean("ragListenerContainerFactory");
                });
    }

    /**
     * DLQ 接线契约：主队列必须声明死信交换机/路由键，重试耗尽的消息才能路由到 DLQ 留痕。
     */
    @Test
    void mqMode_mainQueueDeclaresDlqArgs() {
        runner.withPropertyValues("rag.approval.executor=mq",
                        "rag.approval.mq.listener-auto-startup=false")
                .run(ctx -> {
                    Queue q = ctx.getBean("ragApprovalQueue", Queue.class);
                    assertThat(q.getArguments())
                            .containsEntry("x-dead-letter-exchange", RabbitMqConfig.DLX);
                    assertThat(q.getArguments())
                            .containsEntry("x-dead-letter-routing-key", RabbitMqConfig.DLQ_ROUTING_KEY);
                });
    }

    /**
     * 拒绝重入契约：监听容器显式 defaultRequeueRejected=false（代码见 RabbitMqConfig）。
     * 该属性为框架基类 protected 不可直接断言，运行时以「毒消息自动进 DLQ」为最终证据
     * （见 docs/prod-p4c.md §0.0 DLQ 修复记录）。
     */
}
