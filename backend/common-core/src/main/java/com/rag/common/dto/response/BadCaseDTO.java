package com.rag.common.dto.response;

import com.rag.common.entity.BadCaseEntity;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 坏例 DTO（契约 §6 GET /api/badcases 元素：
 * {badCaseId, question, type, detail, createdAt}）。
 */
@Data
public class BadCaseDTO {

    /** 坏例 ID */
    private Long badCaseId;

    /** 触发问题 */
    private String question;

    /** 类型 ZERO_HIT/TOOL_ERROR/LLM_ERROR/OVERSCOPE */
    private String type;

    /** 详情 */
    private String detail;

    /** 创建时间 */
    private LocalDateTime createdAt;

    /**
     * 实体 → DTO。
     *
     * @param e 坏例实体
     * @return DTO
     */
    public static BadCaseDTO from(BadCaseEntity e) {
        BadCaseDTO d = new BadCaseDTO();
        d.setBadCaseId(e.getBadCaseId());
        d.setQuestion(e.getQuestion());
        d.setType(e.getType());
        d.setDetail(e.getDetail());
        d.setCreatedAt(e.getCreatedAt());
        return d;
    }
}
