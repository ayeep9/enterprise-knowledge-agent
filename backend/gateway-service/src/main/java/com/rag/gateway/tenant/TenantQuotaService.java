package com.rag.gateway.tenant;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.tenant.TenantContext;
import com.rag.common.tenant.TenantProperties;
import com.rag.kb.diagnose.AlarmTicketService;
import com.rag.kb.diagnose.rule.MetricSnapshot;
import com.rag.kb.diagnose.rule.RootCauseType;
import com.rag.kb.diagnose.rule.RuleFinding;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 租户配额服务（P30）：文档/分片/会话/导出/模型调用额度校验，超限拦截并联动 P25 工单。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TenantQuotaService implements com.rag.common.tenant.TenantQuotaHook {

    private final JdbcTemplate jdbcTemplate;
    private final TenantProperties properties;
    private final TenantMetrics metrics;
    private final org.springframework.data.redis.core.StringRedisTemplate redis;
    private final ObjectProvider<AlarmTicketService> alarmTickets;

    /** 运行期单例（供不便构造注入的控制器做前置配额校验）。 */
    private static volatile TenantQuotaService instance;

    @PostConstruct
    void registerInstance() {
        instance = this;
        com.rag.common.tenant.TenantQuotaHook.register(this);
    }

    /**
     * 运行期单例。
     *
     * @return 实例；容器未就绪时返回 null
     */
    public static TenantQuotaService get() {
        return instance;
    }

    /** 配额使用快照。 */
    public record Usage(long used, long limit, double ratio) {
    }

    /**
     * 配额使用量（用于大盘/指标）。
     *
     * @param tenantId 租户
     * @return type→Usage
     */
    public Map<String, Usage> usage(String tenantId) {
        Map<String, Usage> out = new LinkedHashMap<>();
        out.put("doc", usage(tenantId, "doc", docCount(tenantId)));
        out.put("chunk", usage(tenantId, "chunk", chunkCount(tenantId)));
        out.put("session", usage(tenantId, "session", sessionCount(tenantId)));
        out.put("export", usage(tenantId, "export", dailyCount("export", tenantId)));
        out.put("model", usage(tenantId, "model", dailyCount("model", tenantId)));
        return out;
    }

    /** 上传文档前校验。 */
    public void checkDoc(String tenantId) {
        check(tenantId, "doc", docCount(tenantId), 1);
    }

    /** 写入分片前校验（同时作为 TenantQuotaHook 供导入流水线回调）。 */
    @Override
    public void checkChunk(String tenantId, long delta) {
        check(tenantId, "chunk", chunkCount(tenantId), delta);
    }

    /** 新建会话前校验。 */
    public void checkSession(String tenantId) {
        check(tenantId, "session", sessionCount(tenantId), 1);
    }

    /** 导出前校验并计数。 */
    public void consumeExport(String tenantId) {
        long used = dailyCount("export", tenantId);
        check(tenantId, "export", used, 1);
        incrDaily("export", tenantId);
    }

    /** 模型调用前校验并计数。 */
    public void consumeModel(String tenantId) {
        long used = dailyCount("model", tenantId);
        check(tenantId, "model", used, 1);
        incrDaily("model", tenantId);
    }

    private void check(String tenantId, String type, long used, long delta) {
        long limit = limit(tenantId, type);
        if (limit > 0 && used + delta > limit) {
            warn(tenantId, type, used + delta, limit, "配额超限拦截");
            throw new BizException(ErrorCode.TENANT_QUOTA_EXCEEDED,
                    type + " used=" + (used + delta) + " limit=" + limit);
        }
        if (limit > 0 && used + delta >= limit * properties.getQuota().getAlertRatio()) {
            warn(tenantId, type, used + delta, limit, "配额达到告警阈值");
        }
        metrics.quotaUsage(tenantId, type, used + delta);
    }

    private void warn(String tenantId, String type, long current, long limit, String detail) {
        String day = LocalDate.now().toString();
        String key = "tenant:quota:warn:" + tenantId + ":" + type + ":" + day;
        Boolean first = redis.opsForValue().setIfAbsent(key, "1", Duration.ofHours(26));
        if (!Boolean.TRUE.equals(first)) {
            return;
        }
        log.warn("[TenantQuota] {} tenant={} type={} current={} limit={}", detail, tenantId, type, current, limit);
        AlarmTicketService service = alarmTickets.getIfAvailable();
        if (service == null) {
            return;
        }
        RuleFinding finding = new RuleFinding("TENANT_QUOTA_EXCEEDED", RootCauseType.UNKNOWN,
                RuleFinding.GLOBAL_SCOPE, null, null, null, limit, current,
                detail + " tenant=" + tenantId + " type=" + type, List.of(), null);
        service.createOrMerge(finding, (MetricSnapshot) null, "tenant-quota-" + tenantId);
    }

    /**
     * 读取租户配额上限（rag_tenant 覆盖，缺省回退 Nacos 默认值）。
     *
     * @param tenantId 租户
     * @param type 类型
     * @return 上限
     */
    public long limit(String tenantId, String type) {
        String column = switch (type) {
            case "doc" -> "doc_limit";
            case "chunk" -> "chunk_limit";
            case "session" -> "session_limit";
            case "export" -> "export_daily_limit";
            case "model" -> "model_daily_limit";
            default -> null;
        };
        Long db = null;
        if (column != null) {
            List<Long> values = jdbcTemplate.queryForList(
                    "SELECT " + column + " FROM rag_tenant WHERE tenant_id = ?", Long.class, tenantId);
            if (!values.isEmpty()) {
                db = values.get(0);
            }
        }
        if (db != null && db > 0) {
            return db;
        }
        return switch (type) {
            case "doc" -> properties.getQuota().getDocLimit();
            case "chunk" -> properties.getQuota().getChunkLimit();
            case "session" -> properties.getQuota().getSessionLimit();
            case "export" -> properties.getQuota().getExportDailyLimit();
            case "model" -> properties.getQuota().getModelDailyLimit();
            default -> 0;
        };
    }

    private Usage usage(String tenantId, String type, long used) {
        long limit = limit(tenantId, type);
        return new Usage(used, limit, limit <= 0 ? 0 : (double) used / limit);
    }

    private long docCount(String tenantId) {
        return count("SELECT COUNT(*) FROM documents WHERE tenant_id = ? AND deleted_at IS NULL", tenantId);
    }

    private long chunkCount(String tenantId) {
        return count("SELECT COALESCE(SUM(chunk_count),0) FROM documents WHERE tenant_id = ? AND deleted_at IS NULL", tenantId);
    }

    private long sessionCount(String tenantId) {
        return count("SELECT COUNT(*) FROM sessions WHERE tenant_id = ?", tenantId);
    }

    private long count(String sql, String tenantId) {
        Long v = jdbcTemplate.queryForObject(sql, Long.class, tenantId);
        return v == null ? 0 : v;
    }

    private long dailyCount(String type, String tenantId) {
        String value = redis.opsForValue().get(dailyKey(type, tenantId));
        return value == null ? 0 : Long.parseLong(value);
    }

    private void incrDaily(String type, String tenantId) {
        String key = dailyKey(type, tenantId);
        Long value = redis.opsForValue().increment(key);
        if (value != null && value == 1) {
            redis.expire(key, Duration.ofHours(26));
        }
    }

    private String dailyKey(String type, String tenantId) {
        return "tenant:quota:" + type + ":" + tenantId + ":" + LocalDate.now();
    }
}