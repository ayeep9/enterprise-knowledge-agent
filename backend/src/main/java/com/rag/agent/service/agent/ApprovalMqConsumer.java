package com.rag.agent.service.agent;

import com.rag.agent.config.RabbitMqConfig;
import com.rabbitmq.client.Channel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * 审批执行 MQ 消费者（P4c，仅 rag.approval.executor=mq 时加载）
 * ----------------------------------------------------------------------------
 * 主队列：拿到消息后调用共享 ApprovalExecutionService.execute(approvalId)。
 *   幂等：execute 内部第一步即校验「APPROVED && QUEUED」，非 QUEUED 直接返回（ack），
 *   因此重复投递/多实例竞争都不会重复执行高危删除。
 * DLQ：重试耗尽的死信只做完整日志留痕（approval_id、交换机/routing、异常原因、时间戳），
 *   本期不自动重放（重放走后续迭代人工/补偿任务）。
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "rag.approval", name = "executor", havingValue = "mq")
public class ApprovalMqConsumer {

    /** 共享执行逻辑（与 @Async 路径同一实现） */
    private final ApprovalExecutionService executionService;

    /**
     * Spring 构造注入。
     *
     * @param executionService 共享执行服务
     */
    public ApprovalMqConsumer(ApprovalExecutionService executionService) {
        this.executionService = executionService;
    }

    /**
     * 主队列监听：执行审批高危工具。
     *
     * @param msg 审批执行消息（JSON 反序列化）
     */
    @RabbitListener(queues = RabbitMqConfig.QUEUE, containerFactory = "ragListenerContainerFactory")
    public void onApprovalTask(ApprovalTaskMessage msg) {
        log.info("[ApprovalMqConsumer] 收到审批执行消息 approvalId={}, taskId={}",
                msg.approvalId(), msg.taskId());
        // execute 内部已做幂等复核 + 终态落库；基础设施异常上抛由容器重试→DLQ
        executionService.execute(msg.approvalId());
    }

    /**
     * 死信队列监听：完整留痕（不重放）。
     *
     * @param dead 死信原始消息（含 headers）
     * @param channel channel
     */
    @RabbitListener(queues = RabbitMqConfig.DLQ, containerFactory = "dlqListenerContainerFactory")
    public void onDlq(Message dead, Channel channel) {
        String body = new String(dead.getBody());
        log.error("[ApprovalMqConsumer][DLQ] 审批任务进入死信（已重试耗尽，本期不自动重放）"
                        + " | body={} | headers={}",
                body, dead.getMessageProperties().getHeaders());
    }
}
