package com.rag.kb.repository;

import com.rag.kb.entity.KbSpaceQuotaEntity;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * 知识库空间配额仓库（P19）。
 */
public interface KbSpaceQuotaRepository extends JpaRepository<KbSpaceQuotaEntity, String> {
}
