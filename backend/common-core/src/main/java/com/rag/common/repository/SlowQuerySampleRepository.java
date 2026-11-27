package com.rag.common.repository;

import com.rag.common.entity.SlowQuerySampleEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/**
 * 慢查询采样仓储（P31）。
 *
 * <p>继承 JpaRepository 后由 Hibernate @TenantId 自动追加 tenant_id 条件；
 * 平台级跨租户查询在 SloAdminService 用 JdbcTemplate 显式拼条件，避免误伤。</p>
 */
public interface SlowQuerySampleRepository extends JpaRepository<SlowQuerySampleEntity, Long> {

    /** 按 traceId 查询当前租户可见采样。 */
    List<SlowQuerySampleEntity> findByTraceIdOrderByIdDesc(String traceId);
}
