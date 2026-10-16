package com.rag.common.dto.response;

import com.rag.common.entity.DocEntity;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 文档 DTO（契约 §6：/api/docs/upload、/api/docs 返回结构）。
 */
@Data
public class DocDTO {

    /** 文档 ID */
    private Long docId;

    /** 标题 */
    private String title;

    /** 原始文件名 */
    private String filename;

    /** 处理状态 PROCESSING/PROCESSED/FAILED */
    private String status;

    /** 分片数 */
    private Integer chunkCount;

    /** 上传者 */
    private String ownerId;

    /** 创建时间 */
    private LocalDateTime createdAt;

    /**
     * 从实体构建 DTO。
     *
     * @param e 文档实体
     * @return DTO
     */
    public static DocDTO from(DocEntity e) {
        DocDTO d = new DocDTO();
        d.setDocId(e.getDocId());
        d.setTitle(e.getTitle());
        d.setFilename(e.getFilename());
        d.setStatus(e.getStatus());
        d.setChunkCount(e.getChunkCount());
        d.setOwnerId(e.getOwnerId());
        d.setCreatedAt(e.getCreatedAt());
        return d;
    }
}
