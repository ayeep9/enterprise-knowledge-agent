package com.rag.kb.repository;

import com.rag.kb.entity.KbSpaceEntity;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * 知识库空间仓库（P17）。
 */
public interface KbSpaceRepository extends JpaRepository<KbSpaceEntity, String> {
}
