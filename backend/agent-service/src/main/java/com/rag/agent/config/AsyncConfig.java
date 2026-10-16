package com.rag.agent.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * ============================================================================
 * 异步执行配置 AsyncConfig（P2 项4：审批通过后高危工具异步执行）
 * ----------------------------------------------------------------------------
 * 职责：
 *   1. {@code @EnableAsync}：开启 Spring 异步方法支持；
 *   2. 定义独立线程池 Bean {@code approvalExecutor}，专跑「审批通过后的高危工具执行」，
 *      与 Tomcat 请求线程池隔离——避免慢删除阻塞 HTTP 工作线程。
 *
 * 演示代码（Demo）：
 *   - 用 JVM 内存线程池执行，任务不持久化；审批服务重启会丢失「排队中」任务
 *     （此时 execution_state=QUEUED 永远卡住，需人工介入重发）；
 * 生产推荐写法（Prod）：
 *   - 单实例规模下本配置足够；一旦多实例部署，内存线程池无法跨节点共享队列，
 *     须把 executor.execute(...) 替换为 MQ 投递（RabbitMQ/RocketMQ），消费者幂等执行；
 *   - 队列满用 CallerRunsPolicy 由审批线程兜底执行（绝不丢任务），
 *     并给线程名加业务前缀便于 jstack/日志排查。
 */
@Slf4j
@Configuration
@EnableAsync
public class AsyncConfig {

    /** 审批参数（读取线程池大小） */
    private final ApprovalProperties approvalProperties;

    /**
     * Spring 构造注入。
     *
     * @param approvalProperties 审批参数
     */
    public AsyncConfig(ApprovalProperties approvalProperties) {
        this.approvalProperties = approvalProperties;
    }

    /**
     * 审批异步执行线程池。
     *
     * @return ThreadPoolTaskExecutor（Bean 名 approvalExecutor）
     */
    @Bean(name = "approvalExecutor")
    public ThreadPoolTaskExecutor approvalExecutor() {
        ApprovalProperties.Execution p = approvalProperties.getExecution();
        ThreadPoolTaskExecutor exec = new ThreadPoolTaskExecutor();
        exec.setCorePoolSize(p.getCorePoolSize());
        exec.setMaxPoolSize(p.getMaxPoolSize());
        exec.setQueueCapacity(p.getQueueCapacity());
        exec.setKeepAliveSeconds(p.getKeepAliveSeconds());
        exec.setThreadNamePrefix("approval-exec-");
        // 队列满时由调用线程（审批 HTTP 线程）兜底执行：宁可慢也不丢高危任务
        exec.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        exec.initialize();
        log.info("[AsyncConfig] approvalExecutor 就绪 core={}, max={}, queue={}",
                p.getCorePoolSize(), p.getMaxPoolSize(), p.getQueueCapacity());
        return exec;
    }
}
