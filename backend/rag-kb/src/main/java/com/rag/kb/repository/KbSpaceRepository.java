package com.rag.kb.repository;

import com.rag.kb.entity.KbSpaceEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

/**
 * 知识库空间仓库（P17 建立，P19 扩展）。
 */
public interface KbSpaceRepository extends JpaRepository<KbSpaceEntity, String> {

    /**
     * 我拥有的空间（P19 空间列表）。
     *
     * @param ownerId 所有者
     * @return 空间列表
     */
    List<KbSpaceEntity> findByOwnerIdOrderByCreatedAtAsc(String ownerId);

    /**
     * 按状态查空间（灰度/运维巡检）。
     *
     * @param status 状态
     * @return 空间列表
     */
    List<KbSpaceEntity> findByStatus(String status);

    /**
     * 空间所有者是否等于指定用户（存量单 owner 兼容）。
     *
     * @param kbId    空间 ID
     * @param ownerId 所有者
     * @return 命中数量
     */
    @Query("SELECT COUNT(s) FROM KbSpaceEntity s WHERE s.kbId = :kbId AND s.ownerId = :ownerId")
    long countOwned(@Param("kbId") String kbId, @Param("ownerId") String ownerId);
}
