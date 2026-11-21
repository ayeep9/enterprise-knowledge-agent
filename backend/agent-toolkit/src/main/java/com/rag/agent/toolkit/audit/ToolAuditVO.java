package com.rag.agent.toolkit.audit;

import com.rag.agent.toolkit.invoke.ToolRedactor;

import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * ============================================================================
 * 审计查询视图 ToolAuditVO（P12）
 * ----------------------------------------------------------------------------
 * 对外输出前二次脱敏（手机号 / 身份证 / token=xxx 等），与 P11 切面脱敏复用
 * 同一 {@link ToolRedactor} 规则；数据库中的摘要已在上游脱敏，此处为纵深防御。
 * 不包含任何数据库内部字段（如 JPA 版本列）。
 * ============================================================================
 *
 * @param id            主键
 * @param traceId       链路 ID
 * @param sessionId     会话 ID
 * @param toolName      工具标识
 * @param userId        调用人
 * @param success       是否成功
 * @param errorType     异常类型
 * @param errorMessage  异常信息（脱敏）
 * @param inputSummary  入参摘要（脱敏）
 * @param outputSummary 出参摘要（脱敏）
 * @param latencyMs     耗时
 * @param createTime    发生时间（yyyy-MM-dd HH:mm:ss）
 */
public record ToolAuditVO(Long id, String traceId, Long sessionId, String toolName, String userId,
                          boolean success, String errorType, String errorMessage, String inputSummary,
                          String outputSummary, Integer latencyMs, String createTime) {

    /** 时间格式化（接口输出稳定，不随 Jackson 配置漂移）。 */
    public static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * BO → VO（脱敏 + 时间格式化）。
     *
     * @param bo       业务对象
     * @param redactor 脱敏器（与 P11 同一实例）
     * @return 视图
     */
    public static ToolAuditVO from(ToolAuditBO bo, ToolRedactor redactor) {
        return new ToolAuditVO(bo.id(), bo.traceId(), bo.sessionId(), bo.toolName(), bo.userId(),
                bo.success(), bo.errorType(), mask(redactor, bo.errorMessage()),
                mask(redactor, bo.inputSummary()), mask(redactor, bo.outputSummary()),
                bo.latencyMs(),
                bo.createTime() == null ? null : TIME_FORMAT.format(bo.createTime()));
    }

    /**
     * 批量转换。
     *
     * @param bos      BO 列表
     * @param redactor 脱敏器
     * @return VO 列表
     */
    public static List<ToolAuditVO> from(List<ToolAuditBO> bos, ToolRedactor redactor) {
        return bos.stream().map(bo -> from(bo, redactor)).toList();
    }

    private static String mask(ToolRedactor redactor, String text) {
        return text == null ? null : redactor.mask(text);
    }
}
