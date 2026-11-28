package com.rag.gateway.nacos;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * P30 Nacos 配置变更审计服务
 * ----------------------------------------------------------------------------
 * 只做两件事：落一条变更记录、按 dataId 倒序查历史。
 * 变更人：开源版 Nacos 的配置监听回调不携带操作账号，这里记录发布通道标识
 *   （nacos-listener），如后续接入带鉴权的 Nacos，可从发布 header 透传真实账号。
 * 租户范围：配置为集群级（GLOBAL），不写具体租户，避免误判为租户级配置。
 * ============================================================================
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NacosConfigAuditService {

    private static final int MAX_STORED_VALUE = 60_000;

    private final JdbcTemplate jdbcTemplate;

    /**
     * 记录一次配置变更。
     *
     * @param dataId     配置 dataId
     * @param group      分组
     * @param operator   变更来源
     * @param changedKeys 变更的键（逗号分隔）
     * @param oldValue   变更前全文
     * @param newValue   变更后全文
     */
    @Transactional(rollbackFor = Exception.class)
    public void record(String dataId, String group, String operator, String changedKeys,
                       String oldValue, String newValue) {
        try {
            jdbcTemplate.update("INSERT INTO nacos_config_audit"
                            + " (data_id, group_id, tenant_scope, operator, changed_keys, old_value, new_value,"
                            + " change_note, created_at) VALUES (?,?,?,?,?,?,?,?,?)",
                    dataId, group, "GLOBAL", operator, changedKeys,
                    truncate(oldValue), truncate(newValue), "nacos-config-change", Timestamp.valueOf(LocalDateTime.now()));
        } catch (RuntimeException ex) {
            // 审计失败不影响配置生效
            log.warn("[NacosAudit] 配置变更审计落库失败 dataId={} err={}", dataId, ex.getMessage());
        }
    }

    /**
     * 查询某个配置的变更历史。
     *
     * @param dataId dataId
     * @param limit  条数上限
     * @return 审计记录（新→旧）
     */
    public List<Map<String, Object>> list(String dataId, int limit) {
        int size = Math.min(200, Math.max(1, limit));
        return jdbcTemplate.query("SELECT id, data_id, group_id, tenant_scope, operator, changed_keys,"
                        + " old_value, new_value, created_at FROM nacos_config_audit"
                        + " WHERE data_id = ? ORDER BY id DESC LIMIT ?",
                (rs, rowNum) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", rs.getLong("id"));
                    row.put("dataId", rs.getString("data_id"));
                    row.put("group", rs.getString("group_id"));
                    row.put("tenantScope", rs.getString("tenant_scope"));
                    row.put("operator", rs.getString("operator"));
                    row.put("changedKeys", rs.getString("changed_keys"));
                    row.put("oldValue", rs.getString("old_value"));
                    row.put("newValue", rs.getString("new_value"));
                    row.put("createdAt", rs.getTimestamp("created_at").toLocalDateTime());
                    return row;
                }, dataId, size);
    }

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= MAX_STORED_VALUE ? value : value.substring(0, MAX_STORED_VALUE);
    }
}
