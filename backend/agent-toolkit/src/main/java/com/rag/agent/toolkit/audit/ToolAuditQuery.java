package com.rag.agent.toolkit.audit;

import lombok.Data;

/**
 * ============================================================================
 * 审计查询条件 ToolAuditQuery（P12）
 * ----------------------------------------------------------------------------
 * 支持按用户、工具名、成功/失败、时间范围过滤 + 分页；
 * 时间字符串兼容 yyyy-MM-dd HH:mm:ss / yyyy-MM-ddTHH:mm:ss / yyyy-MM-dd。
 * 解析失败由 Service 抛 IllegalArgumentException（Controller 统一 400）。
 * ============================================================================
 */
@Data
public class ToolAuditQuery {

    /** 调用人（普通用户查询时被强制覆盖为本人）。 */
    private String userId;

    /** 工具名（精确匹配）。 */
    private String toolName;

    /** 结果过滤：null=全部。 */
    private Boolean success;

    /** 会话过滤（P13 门禁⑤：按会话维度检索工具调用记录）。 */
    private Long sessionId;

    /** 起始时间（含）。 */
    private String from;

    /** 结束时间（含）。 */
    private String to;

    /** 页码（0 起）。 */
    private int page = 0;

    /** 每页条数（服务端按 ai.agent.toolkit.audit.max-page-size 收敛）。 */
    private int size = 20;
}
