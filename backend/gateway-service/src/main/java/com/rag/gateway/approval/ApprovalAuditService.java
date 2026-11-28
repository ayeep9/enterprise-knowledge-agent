package com.rag.gateway.approval;

import com.rag.common.dto.response.ApprovalAuditDTO;
import com.rag.common.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;

/**
 * ============================================================================
 * 审批审计服务 ApprovalAuditService（P30）
 * ----------------------------------------------------------------------------
 * 每次审批状态变更写一条 approval_audit：动作、操作人、变更前后状态、
 * 关联 sessionId 与 traceId。写入失败只记日志，不影响审批主流程。
 *
 * 开关：rag.approval.audit-enabled=false 时不落库（兼容旧行为）。
 * ============================================================================
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ApprovalAuditService {

    /** 审计表行映射。 */
    private static final RowMapper<ApprovalAuditDTO> ROW = ApprovalAuditService::map;

    private final JdbcTemplate jdbcTemplate;

    private final ApprovalProperties properties;

    /**
     * 记录一条审批审计。
     *
     * @param approvalId 审批单 ID
     * @param sessionId  关联会话（可空）
     * @param traceId    关联链路（可空，缺省取 MDC）
     * @param action     动作
     * @param fromStatus 变更前状态
     * @param toStatus   变更后状态
     * @param note       备注
     */
    public void record(Long approvalId, Long sessionId, String traceId, String action,
                       String fromStatus, String toStatus, String note) {
        record(approvalId, sessionId, traceId, action, fromStatus, toStatus, note,
                com.rag.common.context.UserContext.currentUserId());
    }

    /**
     * 记录一条审批审计（显式操作人）。
     */
    public void record(Long approvalId, Long sessionId, String traceId, String action,
                       String fromStatus, String toStatus, String note, String operator) {
        if (!properties.isAuditEnabled() || approvalId == null) {
            return;
        }
        String tid = traceId == null || traceId.isBlank() ? MDC.get("traceId") : traceId;
        try {
            jdbcTemplate.update("INSERT INTO approval_audit "
                            + "(tenant_id, approval_id, session_id, trace_id, action, operator, "
                            + "from_status, to_status, note, created_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    TenantContext.currentTenant(), approvalId, sessionId, tid, action,
                    operator == null ? "system" : operator, fromStatus, toStatus,
                    trim(note, 1024), LocalDateTime.now());
        } catch (RuntimeException ex) {
            log.warn("[ApprovalAudit] 审计落库失败 approvalId={} action={}: {}", approvalId, action, ex.getMessage());
        }
    }

    /**
     * 查询某审批单的审计流水（时间正序）。
     *
     * @param approvalId 审批单 ID
     * @return 审计记录
     */
    public List<ApprovalAuditDTO> list(Long approvalId) {
        return jdbcTemplate.query("SELECT id, tenant_id, approval_id, session_id, trace_id, action, "
                + "operator, from_status, to_status, note, created_at FROM approval_audit "
                + "WHERE approval_id = ? AND tenant_id = ? ORDER BY id ASC", ROW,
                approvalId, TenantContext.currentTenant());
    }

    private static ApprovalAuditDTO map(ResultSet rs, int rowNum) throws SQLException {
        ApprovalAuditDTO d = new ApprovalAuditDTO();
        d.setId(rs.getLong("id"));
        d.setTenantId(rs.getString("tenant_id"));
        d.setApprovalId(rs.getLong("approval_id"));
        long sid = rs.getLong("session_id");
        d.setSessionId(rs.wasNull() ? null : sid);
        d.setTraceId(rs.getString("trace_id"));
        d.setAction(rs.getString("action"));
        d.setOperator(rs.getString("operator"));
        d.setFromStatus(rs.getString("from_status"));
        d.setToStatus(rs.getString("to_status"));
        d.setNote(rs.getString("note"));
        java.sql.Timestamp ts = rs.getTimestamp("created_at");
        d.setCreatedAt(ts == null ? null : ts.toLocalDateTime());
        return d;
    }

    private static String trim(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
