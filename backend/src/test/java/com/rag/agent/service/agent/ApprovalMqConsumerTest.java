package com.rag.agent.service.agent;

import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;

import static org.mockito.Mockito.verify;

/**
 * P4c：MQ 消费者单测（不依赖真实 broker）——验证主队列消息委托给共享执行服务、
 * 死信监听只做留痕不抛错。
 */
class ApprovalMqConsumerTest {

    private final ApprovalExecutionService executionService = Mockito.mock(ApprovalExecutionService.class);
    private final ApprovalMqConsumer consumer = new ApprovalMqConsumer(executionService);

    /** 主队列消息 → 以 approvalId 调共享执行服务（幂等在执行服务内保证）。 */
    @Test
    void mainQueue_delegatesToExecutionService() {
        ApprovalTaskMessage msg = new ApprovalTaskMessage(33L, 3L, "task-9", "alice", "task-9");
        consumer.onApprovalTask(msg);
        verify(executionService, Mockito.times(1)).execute(33L);
    }

    /** 死信消息 → 留痕日志，不抛异常、不重放。 */
    @Test
    void dlq_logsWithoutThrowing() {
        MessageProperties props = new MessageProperties();
        props.setHeader("x-death", "simulated");
        Message dead = new Message("{\"approvalId\":33}".getBytes(), props);
        consumer.onDlq(dead, Mockito.mock(Channel.class));
        // 不抛异常即通过（留痕在 log.error）
    }
}
