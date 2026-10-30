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

    // ===== P9 摄入去重回执字段（对 P8 响应向后兼容：仅新增字段，旧调用方忽略即可）=====

    /** P9：是否命中重复文档（true=未入库，返回既有文档；文档级 hash 拦截） */
    private Boolean duplicate;

    /** P9：命中的既有文档 ID（duplicate=true 时有效，供上游提示「已存在同内容文档」） */
    private Long duplicateOfDocId;

    /** P9：chunk 级去重折叠掉的切片数（0=无折叠；文档实际入库切片数见 chunkCount） */
    private Integer foldedChunks;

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
