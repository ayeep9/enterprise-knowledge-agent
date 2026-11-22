package com.rag.kb.config;

import com.rag.common.repository.DocumentRepository;
import com.rag.kb.repository.KbImportTaskRepository;
import com.rag.kb.space.aspect.KbRbacAspect;
import com.rag.kb.space.rbac.KbRbacService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ============================================================================
 * 空间模块装配 KbSpaceConfiguration（P19）
 * ----------------------------------------------------------------------------
 * 1. @EnableConfigurationProperties(KbSpaceProperties)：gateway 的
 *    @ConfigurationPropertiesScan 只覆盖 com.rag.kb.config 包，这里显式启用更稳；
 * 2. KbRbacAspect 以 @Bean 装配（@Aspect + @Component 双装配会导致双代理）；
 * 3. 启动时执行一次存量 owner → OWNER 成员迁移（硬约束 1，幂等）。
 * ============================================================================
 */
@Configuration
@EnableConfigurationProperties(KbSpaceProperties.class)
public class KbSpaceConfiguration {

    private static final Logger log = LoggerFactory.getLogger(KbSpaceConfiguration.class);

    /**
     * RBAC 切面（避免双代理，统一在此装配）。
     *
     * @param rbac               RBAC 服务
     * @param documentRepository 文档仓库
     * @param taskRepository     导入任务仓库
     * @return 切面
     */
    @Bean
    public KbRbacAspect kbRbacAspect(KbRbacService rbac, DocumentRepository documentRepository,
                                     KbImportTaskRepository taskRepository) {
        return new KbRbacAspect(rbac, documentRepository, taskRepository);
    }

    /**
     * 存量空间 owner 补齐成员行（幂等；模块关闭时跳过）。
     *
     * @param rbac       RBAC 服务
     * @param properties 空间配置
     * @return 启动任务
     */
    @Bean
    public ApplicationRunner kbSpaceOwnerMigrationRunner(KbRbacService rbac, KbSpaceProperties properties) {
        return args -> {
            if (!properties.isEnabled() || !properties.isRbacEnabled()) {
                log.info("[KbSpace] 空间模块或 RBAC 关闭，跳过存量 owner 成员迁移");
                return;
            }
            int migrated = rbac.migrateOwnerMembers();
            log.info("[KbSpace] 存量 owner 成员迁移完成 count={}", migrated);
        };
    }
}
