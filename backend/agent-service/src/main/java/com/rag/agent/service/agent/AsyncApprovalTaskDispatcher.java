package com.rag.agent.service.agent;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executor;

/**
 * ============================================================================
 * 默认投递器：内存线程池（P2 项4 现状，rag.approval.executor 缺省或 =async）
 * ----------------------------------------------------------------------------
 * 把执行任务投递到独立线程池 approvalExecutor，HTTP 立即返回。
 * 启动条件：{@code rag.approval.executor} 缺省（matchIfMissing=true）或显式 =async。
 * 此时容器内不创建任何 RabbitMQ 连接 / Bean（见 application.yml 的
 * spring.autoconfigure.exclude 与 RabbitMqConfig 的 mq 条件）。
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "rag.approval", name = "executor", havingValue = "async", matchIfMissing = true)
public class AsyncApprovalTaskDispatcher implements ApprovalTaskDispatcher {

    /** 审批异步执行线程池（config/AsyncConfig 提供） */
    private final Executor approvalExecutor;

    /** 共享执行逻辑（与 MQ 消费者同一实现） */
    private final ApprovalExecutionService executionService;

    /**
     * Spring 构造注入。
     *
     * @param approvalExecutor  审批线程池 Bean
     * @param executionService  共享执行服务
     */
    public AsyncApprovalTaskDispatcher(@Qualifier("approvalExecutor") Executor approvalExecutor,
                                       ApprovalExecutionService executionService) {
        this.approvalExecutor = approvalExecutor;
        this.executionService = executionService;
    }

    @Override
    public void dispatch(Long approvalId) {
        approvalExecutor.execute(() -> {
            try {
                executionService.execute(approvalId);
            } catch (Exception ex) {
                // 兜底：未捕获异常不能让线程池线程死掉
                log.error("[AsyncApprovalTaskDispatcher] 执行未捕获异常 id={}: {}",
                        approvalId, ex.getMessage(), ex);
            }
        });
    }
}
