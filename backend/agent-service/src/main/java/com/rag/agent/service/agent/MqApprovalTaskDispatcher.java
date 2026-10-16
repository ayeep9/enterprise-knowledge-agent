package com.rag.agent.service.agent;

import com.rag.common.entity.ApprovalEntity;
import com.rag.common.repository.ApprovalRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * ============================================================================
 * MQ 投递器：审批通过后发布持久化消息到 RabbitMQ（P4c，仅 rag.approval.executor=mq 时加载）
 * ----------------------------------------------------------------------------
 * 与 AsyncApprovalTaskDispatcher 互斥装配：本 Bean 只在 executor=mq 时存在。
 * 发布后由 ApprovalMqConsumer 消费，调用共享 ApprovalExecutionService.execute(approvalId)。
 *
 * 演示代码（Demo）：消息体把 docId/userId/ctxId 一并带上便于日志排查；
 * 生产推荐写法（Prod）：消息体只放 approvalId（最小载荷），其余一律从 DB 重载，
 *   避免消息体与 DB 状态不一致；这里保留全字段仅作可观测留痕。
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "rag.approval", name = "executor", havingValue = "mq")
public class MqApprovalTaskDispatcher implements ApprovalTaskDispatcher {

    /** RabbitMQ 模板（config/RabbitMqConfig 在 mq 模式下提供） */
    private final RabbitTemplate rabbitTemplate;

    /** 审批仓库（发布前补全消息留痕字段） */
    private final ApprovalRepository repo;

    /** 交换机 / routing key（与 RabbitMqConfig 声明一致） */
    public static final String EXCHANGE = "rag.approval.exchange";
    public static final String ROUTING_KEY = "approval.execute";

    /**
     * Spring 构造注入。
     *
     * @param rabbitTemplate Rabbit 模板
     * @param repo           审批仓库
     */
    public MqApprovalTaskDispatcher(RabbitTemplate rabbitTemplate, ApprovalRepository repo) {
        this.rabbitTemplate = rabbitTemplate;
        this.repo = repo;
    }

    @Override
    public void dispatch(Long approvalId) {
        ApprovalEntity e = repo.findById(approvalId).orElse(null);
        Long docId = null;
        String userId = e == null ? null : e.getRequesterId();
        String taskId = e == null ? null : e.getTaskId();
        if (e != null && e.getParams() != null) {
            try {
                Map<String, Object> p = new ObjectMapper().readValue(e.getParams(), Map.class);
                Object d = p.get("docId");
                if (d instanceof Number n) {
                    docId = n.longValue();
                }
            } catch (Exception ignore) {
                // 留痕字段解析失败不影响投递
            }
        }
        ApprovalTaskMessage msg = new ApprovalTaskMessage(approvalId, docId, taskId, userId, taskId);
        // convertAndSend：队列/交换机 durable，消息 deliveryMode 在模板默认 PERSISTENT
        rabbitTemplate.convertAndSend(EXCHANGE, ROUTING_KEY, msg);
        log.info("[MqApprovalTaskDispatcher] 已发布审批执行消息 approvalId={}, taskId={}",
                approvalId, taskId);
    }
}
