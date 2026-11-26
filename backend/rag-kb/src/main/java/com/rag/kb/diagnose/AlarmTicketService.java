package com.rag.kb.diagnose;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.kb.diagnose.config.DiagnoseProperties;
import com.rag.kb.diagnose.audit.AlarmAuditPublisher;
import com.rag.kb.diagnose.config.AlarmPushProperties;
import com.rag.kb.diagnose.metric.DiagnoseMetrics;
import com.rag.kb.diagnose.push.AlarmPushService;
import com.rag.kb.diagnose.rule.GroupMetric;
import com.rag.kb.diagnose.rule.MetricSnapshot;
import com.rag.kb.diagnose.rule.RootCauseType;
import com.rag.kb.diagnose.rule.RuleFinding;
import com.rag.kb.entity.AlarmTicketEntity;
import com.rag.kb.pipeline.KbAccessDeniedException;
import com.rag.kb.repository.AlarmTicketRepository;
import com.rag.kb.space.rbac.KbRole;
import com.rag.kb.space.rbac.KbRbacService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * ============================================================================
 * 告警工单服务 AlarmTicketService（P25 交付物 3/5）
 * ----------------------------------------------------------------------------
 * 职责：
 *   1. 开单：静默拦截 → 同空间同根因同规则去噪（窗口内合并 repeatCount）→ OPEN 上限；
 *   2. 状态流转：OPEN → SILENCED / RESOLVED，写审计（tool_name=kb-alarm）；
 *   3. 权限：READER 只读（列表/详情），EDITOR 不可写，ADMIN/OWNER 可处理/静默；
 *      全局工单（__global__）仅平台管理员可见可操作；跨空间一律 1003；
 *   4. 联动：工单视图带 P23 评估报表与 P24 反馈样本跳转链接（门禁⑥）；
 *   5. 推送：新开单后调用 AlarmPushService（失败不影响入库）。
 * ============================================================================
 */
@Slf4j
public class AlarmTicketService {

    /** 状态：待处理。 */
    public static final String OPEN = "OPEN";
    /** 状态：已静默。 */
    public static final String SILENCED = "SILENCED";
    /** 状态：已处理。 */
    public static final String RESOLVED = "RESOLVED";

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final AlarmTicketRepository repository;

    private final KbRbacService rbac;

    private final AlarmPushService pushService;

    private final AlarmAuditPublisher audit;

    private final DiagnoseMetrics metrics;

    private final DiagnoseProperties properties;

    private final AlarmPushProperties pushProperties;

    private final ObjectMapper objectMapper;

    public AlarmTicketService(AlarmTicketRepository repository, KbRbacService rbac,
                              AlarmPushService pushService, AlarmAuditPublisher audit,
                              DiagnoseMetrics metrics, DiagnoseProperties properties,
                              AlarmPushProperties pushProperties, ObjectMapper objectMapper) {
        this.repository = repository;
        this.rbac = rbac;
        this.pushService = pushService;
        this.audit = audit;
        this.metrics = metrics;
        this.properties = properties;
        this.pushProperties = pushProperties;
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
    }

    // ---------------------------------------------------------------- 开单

    /**
     * 开单或合并（引擎调用，无用户态）。
     *
     * @param finding  规则命中
     * @param snapshot 指标快照（写 metricJson）
     * @param traceId  诊断链路
     * @return kind=created/merged/suppressed/dropped + ticketId
     */
    public Map<String, Object> createOrMerge(RuleFinding finding, MetricSnapshot snapshot, String traceId) {
        LocalDateTime now = LocalDateTime.now();
        String spaceId = finding.kbId() == null ? RuleFinding.GLOBAL_SCOPE : finding.kbId();
        String cause = finding.rootCause().name();
        Map<String, Object> result = new LinkedHashMap<>();

        Optional<AlarmTicketEntity> silenced = repository
                .findFirstBySpaceIdAndRootCauseTypeAndStatusAndSilenceUntilAfterOrderBySilenceUntilDesc(
                        spaceId, cause, SILENCED, now);
        if (silenced.isPresent()) {
            if (metrics != null) {
                metrics.onSuppressed();
            }
            audit.onEvent(AlarmAuditPublisher.ALARM_SUPPRESSED, "system", silenced.get().getTicketId(), spaceId,
                    traceId, true, "静默期内拦截规则 " + finding.ruleName() + " 根因 " + cause);
            result.put("kind", "suppressed");
            result.put("ticketId", silenced.get().getTicketId());
            return result;
        }

        int dedupe = properties.effectiveDedupeSeconds();
        if (dedupe > 0) {
            Optional<AlarmTicketEntity> recent = repository
                    .findFirstBySpaceIdAndRootCauseTypeAndTriggerRuleAndStatusAndCreateTimeAfterOrderByCreateTimeDesc(
                            spaceId, cause, finding.ruleName(), OPEN, now.minusSeconds(dedupe));
            if (recent.isPresent()) {
                AlarmTicketEntity ticket = recent.get();
                ticket.setRepeatCount((ticket.getRepeatCount() == null ? 1 : ticket.getRepeatCount()) + 1);
                ticket.setLastSeenTime(now);
                ticket.setUpdateTime(now);
                ticket.setCurrentValue(finding.currentValue());
                ticket.setThresholdValue(finding.threshold());
                ticket.setMetricJson(metricJson(finding, snapshot));
                ticket.setSampleSnapshot(sampleJson(finding));
                repository.save(ticket);
                if (metrics != null) {
                    metrics.onMerged();
                }
                audit.onEvent(AlarmAuditPublisher.ALARM_MERGED, "system", ticket.getTicketId(), spaceId,
                        traceId, true, "去噪合并（" + dedupe + "s 窗口）规则 " + finding.ruleName()
                                + " 当前值 " + finding.currentValue());
                result.put("kind", "merged");
                result.put("ticketId", ticket.getTicketId());
                return result;
            }
        }

        int maxOpen = properties.effectiveMaxOpenTickets();
        if (maxOpen > 0 && repository.countByStatus(OPEN) >= maxOpen) {
            if (metrics != null) {
                metrics.onDropped();
            }
            audit.onEvent(AlarmAuditPublisher.ALARM_DROPPED, "system", null, spaceId, traceId, false,
                    "OPEN 工单已达上限 " + maxOpen + "，丢弃规则 " + finding.ruleName()
                            + "（仅落审计，不新增工单）");
            result.put("kind", "dropped");
            return result;
        }

        AlarmTicketEntity ticket = new AlarmTicketEntity();
        ticket.setSpaceId(spaceId);
        ticket.setExpId(finding.expId());
        ticket.setExpVersion(finding.version());
        ticket.setStrategySig(finding.strategySig());
        ticket.setRootCauseType(cause);
        ticket.setTriggerRule(finding.ruleName());
        ticket.setThresholdValue(finding.threshold());
        ticket.setCurrentValue(finding.currentValue());
        ticket.setMetricJson(metricJson(finding, snapshot));
        ticket.setSampleSnapshot(sampleJson(finding));
        ticket.setStatus(OPEN);
        ticket.setCreateTime(now);
        ticket.setLastSeenTime(now);
        ticket.setUpdateTime(now);
        ticket.setRepeatCount(1);
        ticket.setPushState("PENDING");
        repository.save(ticket);

        if (metrics != null) {
            metrics.onTicketCreated();
        }
        audit.onEvent(AlarmAuditPublisher.ALARM_TRIGGERED, "system", ticket.getTicketId(), spaceId, traceId,
                true, finding.detail());

        try {
            ticket.setPushState(pushService.push(ticket));
            repository.save(ticket);
        } catch (Exception e) {
            log.warn("[Alarm] 推送异常（已忽略，工单保留） ticketId={} err={}", ticket.getTicketId(), e.getMessage());
        }
        result.put("kind", "created");
        result.put("ticketId", ticket.getTicketId());
        return result;
    }

    // ---------------------------------------------------------------- 查询

    /**
     * 工单分页。
     *
     * @param userId   当前用户
     * @param spaceId  空间（空=平台管理员全量）
     * @param status   状态过滤
     * @param rootCause 根因过滤
     * @param page     页码（0 起）
     * @param size     页大小
     * @return 分页视图
     */
    public Map<String, Object> list(String userId, String spaceId, String status, String rootCause,
                                    int page, int size) {
        int pageSize = Math.max(1, Math.min(properties.effectiveMaxPageSize(), size));
        Pageable pageable = PageRequest.of(Math.max(0, page), pageSize,
                Sort.by(Sort.Direction.DESC, "ticketId"));
        Page<AlarmTicketEntity> result;
        boolean globalQuery = spaceId == null || spaceId.isBlank();
        if (globalQuery) {
            if (!rbac.isPlatformAdmin(userId)) {
                throw new KbAccessDeniedException("查看全部空间告警需要平台管理员权限");
            }
            if (status != null && !status.isBlank()) {
                result = repository.findByStatus(status, pageable);
            } else {
                result = repository.findAll(pageable);
            }
        } else {
            requireRead(userId, spaceId, "alarm-list");
            String s = blankToNull(status);
            String r = blankToNull(rootCause);
            if (s != null && r != null) {
                result = repository.findBySpaceIdAndStatusAndRootCauseType(spaceId, s, r, pageable);
            } else if (s != null) {
                result = repository.findBySpaceIdAndStatus(spaceId, s, pageable);
            } else if (r != null) {
                result = repository.findBySpaceIdAndRootCauseType(spaceId, r, pageable);
            } else {
                result = repository.findBySpaceId(spaceId, pageable);
            }
        }
        List<Map<String, Object>> items = new ArrayList<>();
        result.getContent().forEach(t -> items.add(view(t)));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("total", result.getTotalElements());
        data.put("pages", result.getTotalPages());
        data.put("page", result.getNumber());
        data.put("size", result.getSize());
        data.put("spaceId", globalQuery ? "ALL" : spaceId);
        data.put("items", items);
        return data;
    }

    /**
     * 工单详情。
     *
     * @param userId   当前用户
     * @param ticketId 工单 ID
     * @return 视图
     */
    public Map<String, Object> detail(String userId, long ticketId) {
        AlarmTicketEntity ticket = load(ticketId);
        requireRead(userId, ticket.getSpaceId(), "alarm-detail");
        return view(ticket);
    }

    // ---------------------------------------------------------------- 流转

    /**
     * 标记已处理。
     *
     * @param userId   操作人
     * @param ticketId 工单
     * @param note     处理备注
     * @return 视图
     */
    public Map<String, Object> resolve(String userId, long ticketId, String note) {
        AlarmTicketEntity ticket = load(ticketId);
        requireWrite(userId, ticket.getSpaceId(), "alarm-resolve");
        if (RESOLVED.equals(ticket.getStatus())) {
            throw new BizException(ErrorCode.ALARM_TICKET_STATE_INVALID, "工单已处理 ticketId=" + ticketId);
        }
        LocalDateTime now = LocalDateTime.now();
        ticket.setStatus(RESOLVED);
        ticket.setOperator(userId);
        ticket.setResolvedAt(now);
        ticket.setUpdateTime(now);
        ticket.setHandleNote(truncate(note, 500));
        repository.save(ticket);
        audit.onEvent(AlarmAuditPublisher.ALARM_RESOLVED, userId, ticketId, ticket.getSpaceId(),
                "alarm-resolve-" + ticketId, true, "note=" + note);
        return view(ticket);
    }

    /**
     * 临时静默。
     *
     * @param userId   操作人
     * @param ticketId 工单
     * @param minutes  静默分钟（空=默认 silence-minutes）
     * @return 视图
     */
    public Map<String, Object> silence(String userId, long ticketId, Integer minutes) {
        AlarmTicketEntity ticket = load(ticketId);
        requireWrite(userId, ticket.getSpaceId(), "alarm-silence");
        int m = minutes == null || minutes <= 0 ? Math.max(1, properties.getSilenceMinutes())
                : Math.min(7 * 24 * 60, minutes);
        LocalDateTime now = LocalDateTime.now();
        ticket.setStatus(SILENCED);
        ticket.setOperator(userId);
        ticket.setSilenceUntil(now.plusMinutes(m));
        ticket.setUpdateTime(now);
        ticket.setHandleNote("静默 " + m + " 分钟");
        repository.save(ticket);
        audit.onEvent(AlarmAuditPublisher.ALARM_SILENCED, userId, ticketId, ticket.getSpaceId(),
                "alarm-silence-" + ticketId, true, "静默 " + m + " 分钟");
        return view(ticket);
    }

    /**
     * 单条抑制（长时间静默，默认 suppress-hours 小时）。
     *
     * @param userId   操作人
     * @param ticketId 工单
     * @param hours    抑制小时（空=默认）
     * @return 视图
     */
    public Map<String, Object> suppress(String userId, long ticketId, Integer hours) {
        AlarmTicketEntity ticket = load(ticketId);
        requireWrite(userId, ticket.getSpaceId(), "alarm-suppress");
        int h = hours == null || hours <= 0 ? Math.max(1, properties.getSuppressHours())
                : Math.min(30 * 24, hours);
        LocalDateTime now = LocalDateTime.now();
        ticket.setStatus(SILENCED);
        ticket.setOperator(userId);
        ticket.setSilenceUntil(now.plusHours(h));
        ticket.setUpdateTime(now);
        ticket.setHandleNote("抑制 " + h + " 小时（单条抑制）");
        repository.save(ticket);
        audit.onEvent(AlarmAuditPublisher.ALARM_SUPPRESSED, userId, ticketId, ticket.getSpaceId(),
                "alarm-suppress-" + ticketId, true, "抑制 " + h + " 小时");
        return view(ticket);
    }

    // ---------------------------------------------------------------- 导出/状态

    /**
     * CSV 快照导出（门禁⑥「批量导出告警快照」）。
     *
     * @param userId  当前用户
     * @param spaceId 空间（空=平台管理员全量）
     * @param status  状态过滤
     * @return UTF-8 BOM CSV 字节
     */
    public byte[] export(String userId, String spaceId, String status) {
        List<AlarmTicketEntity> rows;
        if (spaceId == null || spaceId.isBlank()) {
            if (!rbac.isPlatformAdmin(userId)) {
                throw new KbAccessDeniedException("导出全部空间告警需要平台管理员权限");
            }
            rows = repository.findAll(PageRequest.of(0, properties.effectiveExportMaxRows(),
                    Sort.by(Sort.Direction.DESC, "ticketId"))).getContent();
        } else {
            // 导出含全量指标/样本快照，按管理动作管控：READER 只可读列表与详情，不可导出。
            requireWrite(userId, spaceId, "alarm-export");
            rows = repository.findBySpaceIdOrderByTicketIdDesc(spaceId,
                    PageRequest.of(0, properties.effectiveExportMaxRows()));
        }
        StringBuilder sb = new StringBuilder("\uFEFF");
        sb.append("ticketId,spaceId,expId,expVersion,strategySig,rootCauseType,triggerRule,threshold,currentValue,")
                .append("status,repeatCount,operator,createTime,silenceUntil,resolvedAt,pushState,detail\n");
        for (AlarmTicketEntity t : rows) {
            if (status != null && !status.isBlank() && !status.equalsIgnoreCase(t.getStatus())) {
                continue;
            }
            sb.append(t.getTicketId()).append(',')
                    .append(csv(t.getSpaceId())).append(',')
                    .append(csv(t.getExpId())).append(',')
                    .append(csv(t.getExpVersion())).append(',')
                    .append(csv(t.getStrategySig())).append(',')
                    .append(csv(t.getRootCauseType())).append(',')
                    .append(csv(t.getTriggerRule())).append(',')
                    .append(t.getThresholdValue() == null ? "" : t.getThresholdValue()).append(',')
                    .append(t.getCurrentValue() == null ? "" : t.getCurrentValue()).append(',')
                    .append(csv(t.getStatus())).append(',')
                    .append(t.getRepeatCount() == null ? 1 : t.getRepeatCount()).append(',')
                    .append(csv(t.getOperator())).append(',')
                    .append(fmt(t.getCreateTime())).append(',')
                    .append(fmt(t.getSilenceUntil())).append(',')
                    .append(fmt(t.getResolvedAt())).append(',')
                    .append(csv(t.getPushState())).append(',')
                    .append(csv(t.getHandleNote())).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 诊断/告警运行态。
     *
     * @param userId 当前用户
     * @return 状态
     */
    public Map<String, Object> status(String userId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("enabled", properties.isEnabled());
        data.put("windowMinutes", properties.effectiveWindowMinutes());
        data.put("dedupeSeconds", properties.effectiveDedupeSeconds());
        data.put("maxOpenTickets", properties.effectiveMaxOpenTickets());
        data.put("minSamples", properties.effectiveMinSamples());
        data.put("openTickets", repository.countByStatus(OPEN));
        data.put("silencedTickets", repository.countByStatus(SILENCED));
        data.put("resolvedTickets", repository.countByStatus(RESOLVED));
        data.put("totalTickets", repository.count());
        Map<String, Object> push = new LinkedHashMap<>();
        push.put("enabled", pushProperties.isEnabled());
        push.put("logEnabled", pushProperties.isLogEnabled());
        push.put("webhookEnabled", pushProperties.isWebhookEnabled());
        push.put("webhookConfigured", pushProperties.getWebhookUrl() != null
                && !pushProperties.getWebhookUrl().isBlank());
        data.put("push", push);
        data.put("platformAdmin", rbac.isPlatformAdmin(userId));
        data.put("metrics", metrics == null ? Map.of() : metrics.snapshot());
        return data;
    }

    // ---------------------------------------------------------------- 内部

    private void requireRead(String userId, String spaceId, String action) {
        if (RuleFinding.GLOBAL_SCOPE.equals(spaceId)) {
            if (!rbac.isPlatformAdmin(userId)) {
                throw new KbAccessDeniedException("全局告警仅平台管理员可见");
            }
            return;
        }
        rbac.require(spaceId, userId, KbRole.READER, false, action, traceId(action));
    }

    private void requireWrite(String userId, String spaceId, String action) {
        if (RuleFinding.GLOBAL_SCOPE.equals(spaceId)) {
            if (!rbac.isPlatformAdmin(userId)) {
                throw new KbAccessDeniedException("全局告警仅平台管理员可操作");
            }
            return;
        }
        rbac.require(spaceId, userId, KbRole.ADMIN, true, action, traceId(action));
    }

    private AlarmTicketEntity load(long ticketId) {
        return repository.findById(ticketId)
                .orElseThrow(() -> new BizException(ErrorCode.ALARM_TICKET_NOT_FOUND, "ticketId=" + ticketId));
    }

    private Map<String, Object> view(AlarmTicketEntity t) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("ticketId", t.getTicketId());
        v.put("spaceId", t.getSpaceId());
        v.put("expId", t.getExpId());
        v.put("expVersion", t.getExpVersion());
        v.put("strategySig", t.getStrategySig());
        v.put("rootCauseType", t.getRootCauseType());
        v.put("rootCauseLabel", label(t.getRootCauseType()));
        v.put("triggerRule", t.getTriggerRule());
        v.put("thresholdValue", t.getThresholdValue());
        v.put("currentValue", t.getCurrentValue());
        v.put("status", t.getStatus());
        // P30：工单里的人名/备注/指标样本可能含敏感信息，读接口统一脱敏（开关随租户）。
        v.put("operator", com.rag.common.tenant.SensitiveMasker.maskIfEnabled(t.getOperator()));
        v.put("createTime", fmt(t.getCreateTime()));
        v.put("lastSeenTime", fmt(t.getLastSeenTime()));
        v.put("silenceUntil", fmt(t.getSilenceUntil()));
        v.put("resolvedAt", fmt(t.getResolvedAt()));
        v.put("handleNote", com.rag.common.tenant.SensitiveMasker.maskIfEnabled(t.getHandleNote()));
        v.put("repeatCount", t.getRepeatCount());
        v.put("pushState", t.getPushState());
        v.put("scope", scopeOf(t));
        v.put("abGroup", t.getExpId() == null ? null : t.getExpId() + "/" + t.getExpVersion());
        Map<String, Object> links = new LinkedHashMap<>();
        String space = t.getSpaceId();
        if ("__global__".equals(space)) {
            // 全局工单（工具调用异常等）不绑定空间，只给出可用的排查入口。
            links.put("toolAudit", "/internal/tool-audit/list?success=false");
        } else {
            links.put("evaluation", "/api/kb/evaluation/report?kbId=" + space
                    + (t.getExpId() == null ? "" : "&expId=" + t.getExpId()));
            links.put("feedback", "/api/kb/feedback/list?kbId=" + space);
            links.put("sampleBacklog", "/api/kb/feedback/sample-backlog?kbId=" + space);
        }
        boolean modelRule = t.getTriggerRule() != null && t.getTriggerRule().startsWith("MODEL_");
        if (t.getTriggerRule() != null && (t.getTriggerRule().startsWith("AGENT_") || modelRule)) {
            // P27/P28：双引擎指标告警（AGENT_*）与模型池告警（MODEL_*）追加指标时序入口，
            // 工单可直接跳转看板与 Prometheus 端点做根因下钻（additive，不影响既有 links 断言）。
            links.put("metrics", "/actuator/prometheus");
            links.put("dashboard", "/grafana/d/rag-agent-dual-engine");
        }
        v.put("links", links);
        v.put("metric", com.rag.common.tenant.SensitiveMasker.maskObject(parseJson(t.getMetricJson())));
        v.put("samples", com.rag.common.tenant.SensitiveMasker.maskObject(parseJson(t.getSampleSnapshot())));
        return v;
    }

    private String scopeOf(AlarmTicketEntity t) {
        if (RuleFinding.GLOBAL_SCOPE.equals(t.getSpaceId())) {
            return "GLOBAL";
        }
        if (t.getExpId() != null || t.getStrategySig() != null) {
            return "GROUP";
        }
        return "SPACE";
    }

    private String label(String cause) {
        try {
            return RootCauseType.valueOf(cause).label();
        } catch (Exception e) {
            return cause;
        }
    }

    private String metricJson(RuleFinding f, MetricSnapshot snapshot) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("rule", f.ruleName());
        map.put("rootCause", f.rootCause().name());
        map.put("threshold", f.threshold());
        map.put("currentValue", f.currentValue());
        map.put("detail", f.detail());
        if (snapshot != null) {
            map.put("windowFrom", fmt(snapshot.getFrom()));
            map.put("windowTo", fmt(snapshot.getTo()));
            map.put("sampleCount", snapshot.getSampleCount());
            map.put("overall", snapshot.getOverall());
            for (GroupMetric g : snapshot.getGroups()) {
                if (sameGroup(g, f)) {
                    map.put("group", g);
                    break;
                }
            }
        }
        return writeJson(map);
    }

    private boolean sameGroup(GroupMetric g, RuleFinding f) {
        return java.util.Objects.equals(g.getExpId(), f.expId())
                && java.util.Objects.equals(g.getVersion(), f.version())
                && java.util.Objects.equals(g.getStrategySig(), f.strategySig());
    }

    private String sampleJson(RuleFinding f) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Long id : f.sampleIds()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sampleId", id);
            m.put("traceId", f.traceId());
            list.add(m);
        }
        Map<String, Object> wrapper = new LinkedHashMap<>();
        wrapper.put("rule", f.ruleName());
        wrapper.put("traceId", f.traceId());
        wrapper.put("samples", list);
        return writeJson(wrapper);
    }

    private Object parseJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, Object.class);
        } catch (Exception e) {
            return json;
        }
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return "{\"error\":\"serialize failed\"}";
        }
    }

    private String fmt(LocalDateTime time) {
        return time == null ? null : FMT.format(time);
    }

    private String csv(String value) {
        if (value == null) {
            return "";
        }
        String v = value.replace("\"", "\"\"");
        return v.contains(",") || v.contains("\n") || v.contains("\"") ? "\"" + v + "\"" : v;
    }

    private String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    private String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private String traceId(String action) {
        return "alarm-" + action + "-" + System.currentTimeMillis();
    }

    /** 供测试/诊断使用的根因集合。 */
    public LinkedHashSet<String> rootCauses() {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (RootCauseType t : RootCauseType.values()) {
            set.add(t.name());
        }
        return set;
    }
}