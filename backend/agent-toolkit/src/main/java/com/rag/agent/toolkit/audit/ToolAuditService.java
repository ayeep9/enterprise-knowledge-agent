package com.rag.agent.toolkit.audit;

import com.rag.agent.toolkit.config.ToolProperties;
import com.rag.agent.toolkit.invoke.ToolRedactor;
import com.rag.agent.toolkit.obs.ToolCallRecord;
import jakarta.persistence.criteria.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ============================================================================
 * 工具调用审计服务 ToolAuditService（P12）
 * ----------------------------------------------------------------------------
 * 写入：切面在工具调用结束（成功/失败）后调用 {@link #publish(ToolCallRecord)}，
 *   - 开关 ai.agent.toolkit.audit.enabled=false → 直接丢弃，不产生任何 IO；
 *   - 复用项目已有线程池（gateway 的 approvalExecutor）异步落库，主链路不等待；
 *   - 线程池拒绝 / 数据库异常 **只告警不抛出**，绝不影响工具返回（门禁③）；
 *   - 落库前按 P11 脱敏器二次掩码，库中不留手机号/身份证/密钥明文。
 *
 * 查询：按用户/工具/结果/时间范围分页，普通用户强制只能查自己，管理员可全量
 *   （角色读取 users.role=ADMIN）；输出走 {@link ToolAuditVO} 二次脱敏（门禁④）。
 * ============================================================================
 */
public class ToolAuditService {

    private static final Logger log = LoggerFactory.getLogger(ToolAuditService.class);

    /** 时间输入格式：空格分隔。 */
    private static final DateTimeFormatter SPACE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 时间输入格式：ISO（T 分隔）。 */
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    private final ObjectProvider<ToolAuditRepository> repositoryProvider;

    private final ToolProperties properties;

    private final ToolRedactor redactor;

    private final Executor executor;

    private final AtomicLong submitted = new AtomicLong();

    private final AtomicLong saved = new AtomicLong();

    private final AtomicLong failed = new AtomicLong();

    private final AtomicLong dropped = new AtomicLong();

    private final AtomicLong skipped = new AtomicLong();

    /** P15 流式审计计数：开始/完成/中断/失败。 */
    private final AtomicLong streamStarted = new AtomicLong();

    private final AtomicLong streamCompleted = new AtomicLong();

    private final AtomicLong streamInterrupted = new AtomicLong();

    private final AtomicLong streamFailed = new AtomicLong();

    private volatile String lastError;

    /**
     * 构造服务。
     *
     * @param repositoryProvider 审计仓库（可空：无 DB 场景不阻断装配）
     * @param properties         配置（审计开关热读）
     * @param redactor           P11 脱敏器（规则复用）
     * @param executor           异步线程池（可空 → 同步兜底，仅测试/无池场景）
     */
    public ToolAuditService(ObjectProvider<ToolAuditRepository> repositoryProvider,
                            ToolProperties properties, ToolRedactor redactor, Executor executor) {
        this.repositoryProvider = repositoryProvider;
        this.properties = properties;
        this.redactor = redactor;
        this.executor = executor;
    }

    /**
     * 异步发布一条审计记录（永不抛出）。
     *
     * @param record 工具调用埋点
     */
    public void publish(ToolCallRecord record) {
        if (!properties.getAudit().isEnabled() || record == null) {
            skipped.incrementAndGet();
            return;
        }
        ToolAuditEntity entity = toEntity(record);
        Runnable task = () -> save(entity);
        if (executor == null) {
            save(entity);
            return;
        }
        try {
            executor.execute(task);
            submitted.incrementAndGet();
        } catch (RejectedExecutionException ex) {
            dropped.incrementAndGet();
            lastError = "RejectedExecutionException: " + ex.getMessage();
            log.warn("[ToolAudit] 审计线程池已满，丢弃一条审计（不影响工具调用） tool={} user={}",
                    record.tool(), record.user());
        }
    }

    /**
     * 发布一条流式审计事件（P15，永不抛出）。
     * <p>
     * 复用 {@link #publish(ToolCallRecord)} 的异步落库/脱敏/截断链路，工具名固定为
     * {@code agent-stream}，状态写入 error_type（不新增列），仅 STREAM_COMPLETED 记成功。
     *
     * @param event 流式事件
     */
    public void publishStream(StreamAuditEvent event) {
        if (event == null) {
            return;
        }
        StreamAuditStatus status = event.status() == null ? StreamAuditStatus.STREAM_FAILED : event.status();
        switch (status) {
            case STREAM_STARTED -> streamStarted.incrementAndGet();
            case STREAM_COMPLETED -> streamCompleted.incrementAndGet();
            case STREAM_INTERRUPTED -> streamInterrupted.incrementAndGet();
            case STREAM_FAILED -> streamFailed.incrementAndGet();
            default -> { }
        }
        String errorType = status == StreamAuditStatus.STREAM_COMPLETED ? null : status.name();
        ToolCallRecord record = new ToolCallRecord(event.traceId(), event.sessionId(), "agent-stream", event.user(),
                status.success(), errorType, event.message(), event.inputSummary(), event.outputSummary(),
                event.latencyMs(), event.timestamp());
        publish(record);
    }

    /**
     * 分页查询审计（普通用户只能看自己）。
     *
     * @param query       查询条件
     * @param currentUser 当前登录用户
     * @param admin       是否管理员
     * @return {total,page,size,pages,items}
     */
    public Map<String, Object> search(ToolAuditQuery query, String currentUser, boolean admin) {
        ToolAuditRepository repository = repositoryProvider.getIfAvailable();
        if (repository == null) {
            throw new IllegalStateException("审计仓库未装配（无数据库连接）");
        }
        LocalDateTime from = parse(query.getFrom(), false);
        LocalDateTime to = parse(query.getTo(), true);
        String user = admin ? blankToNull(query.getUserId()) : currentUser;
        String tool = blankToNull(query.getToolName());
        Boolean success = query.getSuccess();
        Long sessionId = query.getSessionId();

        int maxPageSize = Math.max(1, properties.getAudit().getMaxPageSize());
        int size = Math.min(Math.max(1, query.getSize()), maxPageSize);
        int page = Math.max(0, query.getPage());

        Specification<ToolAuditEntity> spec = (root, cq, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (user != null) {
                predicates.add(cb.equal(root.get("userId"), user));
            }
            if (tool != null) {
                predicates.add(cb.equal(root.get("toolName"), tool));
            }
            if (success != null) {
                predicates.add(cb.equal(root.get("success"), success));
            }
            if (sessionId != null) {
                predicates.add(cb.equal(root.get("sessionId"), sessionId));
            }
            if (from != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("createTime"), from));
            }
            if (to != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("createTime"), to));
            }
            return predicates.isEmpty() ? cb.conjunction() : cb.and(predicates.toArray(new Predicate[0]));
        };
        Page<ToolAuditEntity> result = repository.findAll(spec,
                PageRequest.of(page, size, Sort.by(Sort.Order.desc("createTime"), Sort.Order.desc("id"))));
        List<ToolAuditVO> items = result.getContent().stream()
                .map(ToolAuditBO::from)
                .map(bo -> ToolAuditVO.from(bo, redactor))
                .toList();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("total", result.getTotalElements());
        data.put("page", page);
        data.put("size", size);
        data.put("pages", result.getTotalPages());
        data.put("items", items);
        return data;
    }

    /**
     * 审计运行态快照（/internal/tool-audit/status）。
     *
     * @return 状态 Map
     */
    public Map<String, Object> status() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("enabled", properties.getAudit().isEnabled());
        map.put("queryEnabled", properties.getAudit().isQueryEnabled());
        map.put("maxPageSize", properties.getAudit().getMaxPageSize());
        map.put("executor", executor == null ? "inline" : executor.getClass().getSimpleName());
        map.put("submitted", submitted.get());
        map.put("saved", saved.get());
        map.put("failed", failed.get());
        map.put("dropped", dropped.get());
        map.put("skipped", skipped.get());
        map.put("lastError", lastError);
        map.put("table", "agent_tool_audit");
        Map<String, Object> stream = new LinkedHashMap<>();
        stream.put("started", streamStarted.get());
        stream.put("completed", streamCompleted.get());
        stream.put("interrupted", streamInterrupted.get());
        stream.put("failed", streamFailed.get());
        map.put("stream", stream);
        return map;
    }

    /**
     * 实体转换（脱敏 + 截断，落库前完成）。
     *
     * @param record 埋点
     * @return 实体
     */
    private ToolAuditEntity toEntity(ToolCallRecord record) {
        ToolAuditEntity e = new ToolAuditEntity();
        e.setTraceId(truncate(record.traceId(), 64));
        e.setSessionId(record.sessionId());
        e.setToolName(truncate(record.tool(), 64));
        e.setUserId(truncate(record.user() == null || record.user().isBlank() ? "anonymous" : record.user(), 64));
        e.setSuccess(record.ok());
        e.setErrorType(truncate(record.errorType(), 32));
        e.setErrorMessage(truncate(mask(record.errorMessage()), 500));
        e.setInputSummary(truncate(mask(record.inputSummary()), 500));
        e.setOutputSummary(truncate(mask(record.outputSummary()), 1000));
        e.setLatencyMs((int) Math.min(Integer.MAX_VALUE, Math.max(0, record.latencyMs())));
        long ts = record.timestamp() <= 0 ? System.currentTimeMillis() : record.timestamp();
        e.setCreateTime(LocalDateTime.ofInstant(Instant.ofEpochMilli(ts), ZoneId.systemDefault()));
        return e;
    }

    /**
     * 落库（吞掉所有异常，仅告警）。
     *
     * @param entity 审计实体
     */
    private void save(ToolAuditEntity entity) {
        try {
            ToolAuditRepository repository = repositoryProvider.getIfAvailable();
            if (repository == null) {
                failed.incrementAndGet();
                lastError = "ToolAuditRepository 未装配";
                log.warn("[ToolAudit] 审计入库跳过：仓库未装配 tool={} user={}",
                        entity.getToolName(), entity.getUserId());
                return;
            }
            repository.save(entity);
            saved.incrementAndGet();
        } catch (RuntimeException ex) {
            failed.incrementAndGet();
            lastError = ex.getClass().getSimpleName() + ": " + ex.getMessage();
            log.warn("[ToolAudit] 审计入库失败（不阻断工具调用） tool={} user={} err={}: {}",
                    entity.getToolName(), entity.getUserId(), ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    private String mask(String text) {
        return text == null ? null : redactor.mask(text);
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /**
     * 解析时间参数。
     *
     * @param text      输入（可空）
     * @param endOfDay  true=仅日期时取当天 23:59:59；false=取 00:00:00
     * @return 时间；未传返回 null
     */
    private static LocalDateTime parse(String text, boolean endOfDay) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String value = text.trim();
        try {
            if (value.length() == 10) {
                LocalDate date = LocalDate.parse(value);
                return endOfDay ? date.atTime(23, 59, 59) : date.atStartOfDay();
            }
            if (value.contains("T")) {
                return LocalDateTime.parse(value, ISO);
            }
            return LocalDateTime.parse(value, SPACE);
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("时间格式非法（支持 yyyy-MM-dd / yyyy-MM-dd HH:mm:ss / ISO）: " + text);
        }
    }
}
