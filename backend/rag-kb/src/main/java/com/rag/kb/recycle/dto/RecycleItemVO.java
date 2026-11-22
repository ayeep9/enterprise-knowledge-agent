package com.rag.kb.recycle.dto;

import com.rag.common.entity.DocEntity;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 回收站列表项（P18）。
 */
@Data
public class RecycleItemVO {

    private Long docId;
    private String kbId;
    private String title;
    private String filename;
    private String status;
    private Integer chunkCount;
    private String ownerId;
    private LocalDateTime deletedAt;
    private String deletedBy;
    private String deletedReason;
    /** 索引清理状态：CLEAN / CLEAN_FAILED。 */
    private String cleanState;
    private String cleanError;
    private Integer currentVersion;

    /** 实体 → VO。 */
    public static RecycleItemVO from(DocEntity doc) {
        if (doc == null) {
            return null;
        }
        RecycleItemVO vo = new RecycleItemVO();
        vo.setDocId(doc.getDocId());
        vo.setKbId(doc.getKbId());
        vo.setTitle(doc.getTitle());
        vo.setFilename(doc.getFilename());
        vo.setStatus(doc.getStatus());
        vo.setChunkCount(doc.getChunkCount());
        vo.setOwnerId(doc.getOwnerId());
        vo.setDeletedAt(doc.getDeletedAt());
        vo.setDeletedBy(doc.getDeletedBy());
        vo.setDeletedReason(doc.getDeletedReason());
        vo.setCleanState(doc.getCleanState());
        vo.setCleanError(doc.getCleanError());
        vo.setCurrentVersion(doc.getCurrentVersion());
        return vo;
    }
}
