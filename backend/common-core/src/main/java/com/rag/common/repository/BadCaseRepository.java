package com.rag.common.repository;

import com.rag.common.entity.BadCaseEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/**
 * 坏例 Repository（契约 §6 bad_cases 表）。
 */
public interface BadCaseRepository extends JpaRepository<BadCaseEntity, Long> {

    /**
     * 按创建时间倒序取最近 N 条坏例（GET /api/badcases 数据源）。
     *
     * @param pageable 分页（limit）
     * @return 坏例列表
     */
    List<BadCaseEntity> findAllByOrderByCreatedAtDesc(org.springframework.data.domain.Pageable pageable);
}
