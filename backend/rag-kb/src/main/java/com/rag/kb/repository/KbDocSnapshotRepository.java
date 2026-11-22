package com.rag.kb.repository;

import com.rag.kb.entity.KbDocSnapshotEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/**
 * 文档版本快照仓库（P18）。
 */
public interface KbDocSnapshotRepository extends JpaRepository<KbDocSnapshotEntity, Long> {

    /** 某文档的快照列表（版本号倒序）。 */
    List<KbDocSnapshotEntity> findByDocIdOrderByVersionDesc(Long docId);

    /** 某文档最新一条快照。 */
    Optional<KbDocSnapshotEntity> findFirstByDocIdOrderByVersionDesc(Long docId);

    /** 某文档的快照数量（上限裁剪用）。 */
    long countByDocId(Long docId);

    /** 某文档的全部快照（硬删时清理）。 */
    List<KbDocSnapshotEntity> findByDocId(Long docId);

    /** 按快照 ID + 文档 ID 精确定位（防止跨文档回滚）。 */
    Optional<KbDocSnapshotEntity> findBySnapshotIdAndDocId(Long snapshotId, Long docId);
}
