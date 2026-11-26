package com.rag.common.repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

import com.rag.common.entity.RagTenantEntity;

/** 租户主表 Repository（P30）。 */
public interface RagTenantRepository extends JpaRepository<RagTenantEntity, Long> {

    /**
     * 按租户业务 ID 查询。
     *
     * @param tenantId 租户 ID
     * @return 租户
     */
    Optional<RagTenantEntity> findByTenantId(String tenantId);
}