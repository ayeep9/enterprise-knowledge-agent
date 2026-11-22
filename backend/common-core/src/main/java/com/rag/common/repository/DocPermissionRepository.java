package com.rag.common.repository;

import com.rag.common.entity.DocPermissionEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/**
 * 文档权限 Repository。
 */
public interface DocPermissionRepository extends JpaRepository<DocPermissionEntity, Long> {

    /**
     * 查询某用户可见的全部 doc_id 记录（权限过滤核心查询）。
     *
     * @param userId 用户 ID
     * @return 权限记录列表
     */
    List<DocPermissionEntity> findByUserId(String userId);

    /**
     * 删除某文档的全部授权（删除文档时级联清理）。
     *
     * @param docId 文档 ID
     */
    void deleteByDocId(Long docId);

    /**
     * 判断某文档是否已对某用户授权（P17 导入流水线幂等授权用）。
     *
     * @param docId  文档 ID
     * @param userId 用户 ID
     * @return 是否已存在授权记录
     */
    boolean existsByDocIdAndUserId(Long docId, String userId);
}
