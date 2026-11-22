package com.rag.kb.recycle.dto;

import com.rag.kb.entity.KbDocSnapshotEntity;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 文档版本快照视图（P18）。
 */
@Data
public class SnapshotVO {

    private Long snapshotId;
    private Long docId;
    private String kbId;
    private Integer version;
    private String objectName;
    private String filename;
    private Long fileSize;
    private String contentType;
    private String reason;
    private String createdBy;
    private LocalDateTime createdAt;

    /** 实体 → VO。 */
    public static SnapshotVO from(KbDocSnapshotEntity entity) {
        if (entity == null) {
            return null;
        }
        SnapshotVO vo = new SnapshotVO();
        vo.setSnapshotId(entity.getSnapshotId());
        vo.setDocId(entity.getDocId());
        vo.setKbId(entity.getKbId());
        vo.setVersion(entity.getVersion());
        vo.setObjectName(entity.getObjectName());
        vo.setFilename(entity.getFilename());
        vo.setFileSize(entity.getFileSize());
        vo.setContentType(entity.getContentType());
        vo.setReason(entity.getReason());
        vo.setCreatedBy(entity.getCreatedBy());
        vo.setCreatedAt(entity.getCreatedAt());
        return vo;
    }
}
