package com.rag.agent.service.agent;

/**
 * ============================================================================
 * 审批任务投递抽象 ApprovalTaskDispatcher（P4c：审批异步执行 async|mq 双模式）
 * ----------------------------------------------------------------------------
 * 设计目的：把「approve 受理后如何把高危工具执行投递出去」这一动作抽象成一个接口，
 *   - 默认实现 AsyncApprovalTaskDispatcher：投递到内存线程池（P2 项4 现状，零外部依赖）；
 *   - MQ 实现 MqApprovalTaskDispatcher：发布持久化消息到 RabbitMQ（P4c 生产多实例路径）。
 * HumanApprovalService 只依赖本接口，不关心是内存队列还是 MQ，做到「投递方式可替换、执行逻辑单一来源」。
 *
 * 两个实现互斥装配（见各自 @ConditionalOnProperty），运行时容器内只有一个 Bean，无歧义。
 */
public interface ApprovalTaskDispatcher {

    /**
     * 投递一个已受理（CAS 置位 + executionState=QUEUED）的审批任务去执行。
     * 实现必须保证：本方法在请求线程内快速返回，不阻塞 HTTP。
     *
     * @param approvalId 审批单 ID（执行逻辑以此 ID 重载全部上下文，消息体只带它即可幂等）
     */
    void dispatch(Long approvalId);
}
