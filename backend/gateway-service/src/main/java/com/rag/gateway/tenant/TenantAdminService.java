package com.rag.gateway.tenant;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.tenant.TenantContext;
import com.rag.common.tenant.TenantProperties;

import lombok.RequiredArgsConstructor;

/**
 * 租户管理/全局审计服务（P30）：平台超管管全部租户，租户管理员只见本租户。
 *
 * <p>平台级查询必须绕过 Hibernate @TenantId，统一用 JdbcTemplate + 显式 tenant_id 条件，
 * 避免“平台超管只能看到默认租户”的误伤。</p>
 */
@Service
@RequiredArgsConstructor
public class TenantAdminService {

    private final JdbcTemplate jdbcTemplate;
    private final TenantProperties properties;
    private final TenantQuotaService quotaService;

    /**
     * 平台超管校验。
     *
     * @param userId 当前用户
     */
    public void requirePlatformAdmin(String userId) {
        String role = tenantRole(userId);
        if (!"PLATFORM_ADMIN".equals(role)) {
            throw new BizException(ErrorCode.TENANT_FORBIDDEN, "需要平台超级管理员");
        }
    }

    /**
     * 审计范围校验：平台超管可看全部/指定租户；租户管理员只能看本租户。
     *
     * @param userId 当前用户
     * @param requested 请求租户（可空）
     * @return 生效租户；null 表示全租户（仅平台超管）
     */
    public String resolveAuditScope(String userId, String requested) {
        String role = tenantRole(userId);
        String own = tenantOf(userId);
        if ("PLATFORM_ADMIN".equals(role)) {
            return requested == null || requested.isBlank() ? null : requested.trim();
        }
        if ("TENANT_ADMIN".equals(role)) {
            if (requested != null && !requested.isBlank() && !requested.trim().equals(own)) {
                throw new BizException(ErrorCode.TENANT_FORBIDDEN, "只能查看本租户审计");
            }
            return own;
        }
        throw new BizException(ErrorCode.TENANT_FORBIDDEN, "需要租户管理员及以上角色");
    }

    /**
     * 租户列表（平台超管）。
     *
     * @return 租户列表
     */
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT tenant_id, name, status, doc_limit, chunk_limit, session_limit, "
                        + "export_daily_limit, model_daily_limit, grayscale_enabled, create_time, update_time "
                        + "FROM rag_tenant ORDER BY tenant_id");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = new LinkedHashMap<>(row);
            String tenantId = String.valueOf(row.get("tenant_id"));
            item.put("quotaUsage", quotaService.usage(tenantId));
            out.add(item);
        }
        return out;
    }

    /**
     * 新增/更新租户。
     *
     * @param body 租户字段
     * @return 保存后的租户
     */
    @Transactional
    public Map<String, Object> save(Map<String, Object> body) {
        String tenantId = text(body.get("tenantId"));
        if (tenantId == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "tenantId 不能为空");
        }
        String name = text(body.get("name"));
        if (name == null) {
            name = tenantId;
        }
        String status = text(body.get("status"));
        if (status == null) {
            status = "ACTIVE";
        }
        long doc = number(body.get("docLimit"), properties.getQuota().getDocLimit());
        long chunk = number(body.get("chunkLimit"), properties.getQuota().getChunkLimit());
        long session = number(body.get("sessionLimit"), properties.getQuota().getSessionLimit());
        long export = number(body.get("exportDailyLimit"), properties.getQuota().getExportDailyLimit());
        long model = number(body.get("modelDailyLimit"), properties.getQuota().getModelDailyLimit());
        boolean grayscale = body.get("grayscaleEnabled") == null
                || Boolean.parseBoolean(String.valueOf(body.get("grayscaleEnabled")));
        List<Long> exists = jdbcTemplate.queryForList(
                "SELECT id FROM rag_tenant WHERE tenant_id = ?", Long.class, tenantId);
        if (exists.isEmpty()) {
            jdbcTemplate.update("INSERT INTO rag_tenant (tenant_id, name, status, doc_limit, chunk_limit, "
                            + "session_limit, export_daily_limit, model_daily_limit, grayscale_enabled, create_time, update_time) "
                            + "VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                    tenantId, name, status, doc, chunk, session, export, model, grayscale,
                    LocalDateTime.now(), LocalDateTime.now());
        } else {
            jdbcTemplate.update("UPDATE rag_tenant SET name=?, status=?, doc_limit=?, chunk_limit=?, session_limit=?, "
                            + "export_daily_limit=?, model_daily_limit=?, grayscale_enabled=?, update_time=? WHERE tenant_id=?",
                    name, status, doc, chunk, session, export, model, grayscale, LocalDateTime.now(), tenantId);
        }
        return jdbcTemplate.queryForMap("SELECT * FROM rag_tenant WHERE tenant_id = ?", tenantId);
    }

    /**
     * 单独更新配额。
     *
     * @param body tenantId + 各 limit
     * @return 更新后的租户
     */
    @Transactional
    public Map<String, Object> quota(Map<String, Object> body) {
        return save(body);
    }

    /**
     * 租户大盘。
     *
     * @param userId 当前用户
     * @param requested 指定租户（可空）
     * @return 大盘数据
     */
    public Map<String, Object> overview(String userId, String requested) {
        String role = tenantRole(userId);
        String scope = resolveAuditScope(userId, requested);
        List<Map<String, Object>> tenants = scope == null
                ? jdbcTemplate.queryForList("SELECT tenant_id, name, status FROM rag_tenant ORDER BY tenant_id")
                : jdbcTemplate.queryForList("SELECT tenant_id, name, status FROM rag_tenant WHERE tenant_id = ?", scope);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> tenant : tenants) {
            String tenantId = String.valueOf(tenant.get("tenant_id"));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("tenantId", tenantId);
            item.put("name", tenant.get("name"));
            item.put("status", tenant.get("status"));
            item.put("quota", quotaService.usage(tenantId));
            item.put("toolCalls", count("SELECT COUNT(*) FROM agent_tool_audit WHERE tenant_id = ?", tenantId));
            item.put("modelRoutes", count("SELECT COUNT(*) FROM rag_model_route_event WHERE tenant_id = ?", tenantId));
            item.put("miningSamples", count("SELECT COUNT(*) FROM rag_retrieval_sample WHERE tenant_id = ?", tenantId));
            item.put("reindexTasks", count("SELECT COUNT(*) FROM rag_reindex_task WHERE tenant_id = ?", tenantId));
            items.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("role", role);
        out.put("scope", scope == null ? "ALL" : scope);
        out.put("tenants", items);
        out.put("generatedAt", LocalDateTime.now().toString());
        return out;
    }

    /**
     * 全局审计聚合：工具 / 模型路由 / 难例挖掘 / 重索引。
     *
     * @param tenant 租户（null=全部）
     * @param from 起始时间（可空）
     * @param to 结束时间（可空）
     * @param limit 上限
     * @return 审计事件
     */
    public List<Map<String, Object>> audit(String tenant, LocalDateTime from, LocalDateTime to, int limit) {
        StringBuilder union = new StringBuilder();
        // agent_tool_audit 建表时为 utf8mb4_general_ci，其余表与字面量是 utf8mb4_0900_ai_ci，
        // UNION 直接拼接会报 "Illegal mix of collations"，故对本分支字符串列显式统一 collation。
        union.append("SELECT 'TOOL_CALL' AS event_type, tenant_id COLLATE utf8mb4_0900_ai_ci AS tenant_id, ")
                .append("user_id COLLATE utf8mb4_0900_ai_ci AS actor, ")
                .append("tool_name COLLATE utf8mb4_0900_ai_ci AS target, ")
                .append("trace_id COLLATE utf8mb4_0900_ai_ci AS trace_id, create_time AS event_time, ")
                .append("output_summary COLLATE utf8mb4_0900_ai_ci AS detail FROM agent_tool_audit ");
        union.append("UNION ALL SELECT 'MODEL_ROUTE', tenant_id, '' AS actor, model_id AS target, trace_id, ")
                .append("create_time, detail FROM rag_model_route_event ");
        // 注意：rag_retrieval_sample 的反馈人列名是 feedback_operator（operator 仅存在于 reindex_task）。
        union.append("UNION ALL SELECT 'MINING', tenant_id, feedback_operator AS actor, 'retrieval_sample' AS target, trace_id, ")
                .append("created_at, query_text FROM rag_retrieval_sample ");
        union.append("UNION ALL SELECT 'REINDEX', tenant_id, operator AS actor, kb_id AS target, NULL AS trace_id, ")
                .append("create_time, detail FROM rag_reindex_task ");
        StringBuilder sql = new StringBuilder("SELECT * FROM (").append(union).append(") audit_view WHERE 1=1 ");
        List<Object> args = new ArrayList<>();
        appendFilters(sql, args, tenant, from, to);
        sql.append(" ORDER BY event_time DESC LIMIT ?");
        args.add(Math.max(1, Math.min(limit, 1000)));
        return jdbcTemplate.queryForList(sql.toString(), args.toArray());
    }

    /**
     * 导出审计（CSV，脱敏在 Controller 层统一做）。
     *
     * @param tenant 租户
     * @param from 起始
     * @param to 结束
     * @return 行
     */
    public List<Map<String, Object>> auditForExport(String tenant, LocalDateTime from, LocalDateTime to) {
        return audit(tenant, from, to, 1000);
    }

    private void appendFilters(StringBuilder sql, List<Object> args, String tenant,
                               LocalDateTime from, LocalDateTime to) {
        if (tenant != null && !tenant.isBlank()) {
            sql.append(" AND tenant_id = ?");
            args.add(tenant.trim());
        }
        if (from != null) {
            sql.append(" AND event_time >= ?");
            args.add(from);
        }
        if (to != null) {
            sql.append(" AND event_time <= ?");
            args.add(to);
        }
    }

    /**
     * 当前用户平台角色。
     *
     * @param userId 用户
     * @return PLATFORM_ADMIN/TENANT_ADMIN/MEMBER
     */
    public String tenantRole(String userId) {
        List<String> roles = jdbcTemplate.queryForList(
                "SELECT tenant_role FROM users WHERE user_id = ?", String.class, userId);
        return roles.isEmpty() || roles.get(0) == null ? "MEMBER" : roles.get(0);
    }

    /**
     * 当前用户所属租户。
     *
     * @param userId 用户
     * @return 租户
     */
    public String tenantOf(String userId) {
        List<String> ids = jdbcTemplate.queryForList(
                "SELECT tenant_id FROM users WHERE user_id = ?", String.class, userId);
        return ids.isEmpty() || ids.get(0) == null ? TenantContext.DEFAULT_TENANT : ids.get(0);
    }

    private long count(String sql, Object arg) {
        Long v = jdbcTemplate.queryForObject(sql, Long.class, arg);
        return v == null ? 0 : v;
    }

    private String text(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : s;
    }

    private long number(Object value, long fallback) {
        if (value == null) {
            return fallback;
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}