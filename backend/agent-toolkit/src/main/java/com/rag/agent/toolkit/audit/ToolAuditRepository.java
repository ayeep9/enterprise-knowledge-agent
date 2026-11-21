package com.rag.agent.toolkit.audit;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

/**
 * 工具调用审计 Repository（P12）。
 *
 * 动态条件查询走 JpaSpecificationExecutor（用户/工具/结果/时间范围可任意组合），
 * 不写字符串拼接 SQL，避免注入与方言差异。
 */
public interface ToolAuditRepository extends JpaRepository<ToolAuditEntity, Long>,
        JpaSpecificationExecutor<ToolAuditEntity> {
}
