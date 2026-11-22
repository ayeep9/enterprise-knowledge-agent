package com.rag.kb.repository;

import com.rag.kb.entity.KbSpaceMemberEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

/**
 * 知识库空间成员仓库（P19）。
 */
public interface KbSpaceMemberRepository extends JpaRepository<KbSpaceMemberEntity, Long> {

    /**
     * 查某成员在空间的角色行。
     *
     * @param kbId   空间 ID
     * @param userId 用户
     * @return 成员行
     */
    Optional<KbSpaceMemberEntity> findByKbIdAndUserId(String kbId, String userId);

    /**
     * 空间成员列表（按角色等级降序 + 用户升序）。
     *
     * @param kbId 空间 ID
     * @return 成员行
     */
    @Query("SELECT m FROM KbSpaceMemberEntity m WHERE m.kbId = :kbId "
            + "ORDER BY CASE m.role WHEN 'OWNER' THEN 4 WHEN 'ADMIN' THEN 3 WHEN 'EDITOR' THEN 2 ELSE 1 END DESC, "
            + "m.userId ASC")
    List<KbSpaceMemberEntity> findMembers(@Param("kbId") String kbId);

    /**
     * 某用户参与的空间成员行（我的空间列表）。
     *
     * @param userId 用户
     * @return 成员行
     */
    List<KbSpaceMemberEntity> findByUserId(String userId);

    /**
     * 空间成员数量。
     *
     * @param kbId 空间 ID
     * @return 数量
     */
    long countByKbId(String kbId);

    /**
     * 按角色统计（用于「最后一个 OWNER 不可移除」校验）。
     *
     * @param kbId 空间 ID
     * @param role 角色
     * @return 数量
     */
    long countByKbIdAndRole(String kbId, String role);

    /**
     * 删除成员行。
     *
     * @param kbId   空间 ID
     * @param userId 用户
     * @return 删除行数
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    long deleteByKbIdAndUserId(String kbId, String userId);

    /**
     * 清空空间成员（空间软删时可选）。
     *
     * @param kbId 空间 ID
     * @return 删除行数
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    long deleteByKbId(String kbId);
}
