package com.rag.rag.retrieve;

import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.cloud.context.scope.refresh.RefreshScopeRefreshedEvent;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ApplicationListener;

/**
 * ============================================================================
 * 检索配置热刷新监听器 RetrievalConfigRefreshListener（P8 新增，热刷新双保障之二）
 * ----------------------------------------------------------------------------
 * 注册方式：rag-service 的 META-INF/spring.factories（自动装配）
 *   org.springframework.boot.autoconfigure.EnableAutoConfiguration=\
 *   com.rag.rag.retrieve.RetrievalRefreshAutoConfiguration
 * 由 RetrievalRefreshAutoConfiguration 以 @Bean 暴露本监听器，不直接写进
 * org.springframework.context.ApplicationListener 键：
 *   - 该键只做 addApplicationListener，不执行 Aware 回调 / Bean 生命周期，
 *     setApplicationContext 永不调用，热刷新会静默失效；
 *   - 以 Bean 形式注册后，gateway 单进程（扫 com.rag.rag 且依赖 rag-service jar）
 *     与 rag 独立进程均只装配一份，不会重复刷新；
 *   - RetrievalSettings 在监听器构造期尚不可用，故实现 ApplicationContextAware 延迟取 Bean。
 *
 * 触发事件：
 *   - EnvironmentChangeEvent：Nacos 配置刷新重建 Environment（含 @ConfigurationProperties 重绑定）后发布；
 *   - RefreshScopeRefreshedEvent：refresh scope 重建完成后发布。
 * 两者都监听是为了覆盖不同运行形态（gateway 单进程 / rag 独立进程 / 本地无 Nacos 兜底），
 * 保证「改 Nacos 参数 → 下一请求立刻生效」。
 *
 * 演示代码（Demo）：刷新为同步调用、异常仅告警；生产推荐写法（Prod）：刷新失败上报
 *   配置漂移告警（参数与配置中心不一致持续 N 秒即告警），并记录发布人/版本号。
 * ============================================================================
 */
@Slf4j
public class RetrievalConfigRefreshListener implements ApplicationListener<ApplicationEvent>, ApplicationContextAware {

    /** Spring 上下文（延迟获取 RetrievalSettings，避免早期依赖解析失败） */
    private ApplicationContext context;

    /** {@inheritDoc} */
    @Override
    public void setApplicationContext(ApplicationContext applicationContext) {
        this.context = applicationContext;
    }

    /**
     * 事件处理：环境变更 / refresh scope 刷新 → 重建检索参数快照。
     *
     * @param event 应用事件
     */
    @Override
    public void onApplicationEvent(ApplicationEvent event) {
        boolean hit = event instanceof EnvironmentChangeEvent || event instanceof RefreshScopeRefreshedEvent;
        if (!hit || context == null) {
            return;
        }
        try {
            RetrievalSettings settings = context.getBean(RetrievalSettings.class);
            settings.refresh();
            log.info("[RetrievalConfig] 热刷新事件={}，检索参数快照已更新（重启次数=0）",
                    event.getClass().getSimpleName());
        } catch (Exception e) {
            log.warn("[RetrievalConfig] 热刷新处理失败（不影响既有参数）: {}", e.getMessage());
        }
    }
}
