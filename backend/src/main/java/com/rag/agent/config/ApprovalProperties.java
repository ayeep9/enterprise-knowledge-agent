package com.rag.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * 人工审批参数 ApprovalProperties（rag.approval.*，P3 HITL）
 * ----------------------------------------------------------------------------
 * requireApproval：总开关，关闭后高危工具直接执行（仅本地调试，演示默认 true）；
 * highRiskTools：需要审批的高危工具名清单（默认 delete_doc）。
 */
@Data
@ConfigurationProperties(prefix = "rag.approval")
public class ApprovalProperties {

    /** 是否启用人工审批（演示默认开；关闭=高危工具直接执行，仅限本地调试） */
    private boolean requireApproval = true;

    /** 需要人工审批的高危工具名清单 */
    private String highRiskTools = "delete_doc";

    /**
     * P2 项4：审批通过后「高危工具异步执行」线程池参数（rag.approval.execution.*）。
     * ------------------------------------------------------------------------
     * 演示代码（Demo）：单实例 + 内存线程池，执行状态落 approvals.execution_state 表；
     * 生产推荐写法（Prod）：
     *   - 多实例部署时，单机内存线程池无法跨节点共享任务队列，须迁移到 MQ
     *     （RabbitMQ/RocketMQ）：approve 仅发消息，消费者按 approval_id 幂等消费执行；
     *   - 迁移时以 approval_id 作为消息幂等键（消费前先查 execution_state，已 SUCCEEDED/
     *     RUNNING 则跳过），避免重启重投导致重复删除。
     */
    private Execution execution = new Execution();

    /** 异步执行线程池嵌套配置。 */
    @Data
    public static class Execution {
        /** 核心线程数（演示默认 2） */
        private int corePoolSize = 2;
        /** 最大线程数（演示默认 4） */
        private int maxPoolSize = 4;
        /** 任务队列容量（演示默认 100；队列满后由 CallerRunsPolicy 回退调用方执行，绝不丢任务） */
        private int queueCapacity = 100;
        /** 空闲线程回收秒数 */
        private int keepAliveSeconds = 60;
    }
}
