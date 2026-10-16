package com.rag.common.dto.response;

import com.rag.common.entity.DocEntity;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * ============================================================================
 * 回收站文档 DTO（P3 项9：GET /api/recycle 返回结构）
 * ----------------------------------------------------------------------------
 * 比 DocDTO 多出 deletedAt/deletedBy：前端据此展示「已删除于何时、谁删的、
 * 距自动 purge 还剩多久」。
 */
@Data
public class RecycleDTO {

    /** 文档 ID */
    private Long docId;

    /** 标题 */
    private String title;

    /** 原始文件名 */
    private String filename;

    /** 处理状态 */
    private String status;

    /** 分片数 */
    private Integer chunkCount;

    /** 上传者 */
    private String ownerId;

    /** 创建时间 */
    private LocalDateTime createdAt;

    /** 软删除时间（回收站列表必有值） */
    private LocalDateTime deletedAt;

    /** 软删除操作人 */
    private String deletedBy;

    /**
     * 从实体构建 DTO。
     *
     * @param e 文档实体（必须 deletedAt 非空）
     * @return 回收站 DTO
     */
    public static RecycleDTO from(DocEntity e) {
        RecycleDTO d = new RecycleDTO();
        d.setDocId(e.getDocId());
        d.setTitle(e.getTitle());
        d.setFilename(e.getFilename());
        d.setStatus(e.getStatus());
        d.setChunkCount(e.getChunkCount());
        d.setOwnerId(e.getOwnerId());
        d.setCreatedAt(e.getCreatedAt());
        d.setDeletedAt(e.getDeletedAt());
        d.setDeletedBy(e.getDeletedBy());
        return d;
    }
}
