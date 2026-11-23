package com.rag.kb.feedback.model;

/**
 * ============================================================================
 * 反馈类型 FeedbackTypeEnum（P24，交付物 2）
 * ----------------------------------------------------------------------------
 * 与前端单轮问答结果上的五个按钮一一对应：
 *   THUMB_UP      有用（正向，不回流训练集）
 *   IRRELEVANT    无关（负向）
 *   HALLUCINATION 幻觉（负向）
 *   INCOMPLETE    答案不全（负向）
 *   DOC_ERROR     文档错误（负向）
 *
 * 负向反馈在「提交人具备空间 EDITOR 及以上角色」时自动标记坏样本并回流
 * P23 评估样本池（source=USER_FEEDBACK）；普通用户仅留痕，不直接打分。
 * ============================================================================
 */
public enum FeedbackTypeEnum {

    /** 正向：答案有用。 */
    THUMB_UP("有用", false),
    /** 负向：答案与问题无关。 */
    IRRELEVANT("无关", true),
    /** 负向：模型幻觉。 */
    HALLUCINATION("幻觉", true),
    /** 负向：答案不完整。 */
    INCOMPLETE("答案不全", true),
    /** 负向：召回文档有误。 */
    DOC_ERROR("文档错误", true);

    private final String label;

    private final boolean negative;

    FeedbackTypeEnum(String label, boolean negative) {
        this.label = label;
        this.negative = negative;
    }

    /** 中文标签（日志/报表）。 */
    public String label() {
        return label;
    }

    /** 是否负向反馈（负向才可能回流评估池）。 */
    public boolean negative() {
        return negative;
    }

    /**
     * 解析类型（大小写不敏感，兼容空值）。
     *
     * @param raw 原始值
     * @return 类型；非法返回 null
     */
    public static FeedbackTypeEnum from(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
