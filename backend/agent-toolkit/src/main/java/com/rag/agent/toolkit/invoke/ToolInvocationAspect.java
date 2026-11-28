package com.rag.agent.toolkit.invoke;

import com.rag.agent.toolkit.audit.ToolAuditService;
import com.rag.agent.toolkit.config.ToolProperties;
import com.rag.agent.toolkit.error.ToolErrorType;
import com.rag.agent.toolkit.error.ToolExecutionException;
import com.rag.agent.toolkit.obs.ToolCallRecord;
import com.rag.agent.toolkit.obs.ToolCallRecorder;
import com.rag.common.obs.ToolMetricsSink;
import com.rag.agent.toolkit.registry.ToolDescriptor;
import com.rag.agent.toolkit.ratelimit.RateLimiter;
import com.rag.agent.toolkit.registry.ToolExceptionMapper;
import com.rag.agent.toolkit.registry.ToolRegistry;
import com.rag.common.context.UserContext;
import com.rag.common.tenant.TenantContext;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 工具调用前置切面 ToolInvocationAspect（P11）
 * ----------------------------------------------------------------------------
 * 对所有 {@code @Tool} Bean 方法生效（CGLIB 代理），统一执行：
 *   1. 反查注册中心描述符（未注册方法直接放行，零侵入存量 Bean）；
 *   2. 总开关 / 单工具开关熔断（TOOL_DISABLED）；
 *   3. 入参语义校验（必填/长度/正则/范围）→ INVALID_ARGUMENT；
 *   4. 权限判定（白名单 + doc:read）→ FORBIDDEN；
 *   5. 限流（滑动窗口，用户+工具）→ RATE_LIMITED；
 *   6. 埋点计时 + 结构化日志（[ToolCall] start/end/error，入参出参脱敏摘要）；
 *   7. 异常统一映射为 ToolExecutionException 抛出，由 RegistryToolExecutor 转错误 JSON 回传模型。
 *
 * 返回值不做任何包裹：成功结果原样透传（保证门禁⑤入参出参一致）。
 * ============================================================================
 */
@Aspect
public class ToolInvocationAspect {

    private static final Logger log = LoggerFactory.getLogger(ToolInvocationAspect.class);

    /** 会话 ID 的 MDC 键（ToolAgentDemo 调用前写入，供留痕关联）。 */
    public static final String MDC_SESSION = "toolSessionId";

    private final ToolRegistry registry;

    private final ToolProperties properties;

    private final ToolArgumentValidator validator;

    private final ToolPermissionEvaluator permissionEvaluator;

    private final RateLimiter rateLimiter;

    private final ToolRedactor redactor;

    private final ToolCallRecorder recorder;

    /** P12 审计服务（可空：未装配时跳过审计，不影响 P11 行为）。 */
    private final ToolAuditService auditService;

    /** P30 指标出口（可空：未装配时跳过，不影响工具行为）。 */
    private final ToolMetricsSink metricsSink;

    /**
     * 构造切面。
     *
     * @param registry           注册中心
     * @param properties         配置
     * @param validator          入参校验器
     * @param permissionEvaluator 权限判定器
     * @param rateLimiter        限流器
     * @param redactor           脱敏器
     * @param recorder           埋点收集器
     */
    public ToolInvocationAspect(ToolRegistry registry, ToolProperties properties,
                                ToolArgumentValidator validator,
                                ToolPermissionEvaluator permissionEvaluator,
                                ToolRateLimiter rateLimiter,
                                ToolRedactor redactor,
                                ToolCallRecorder recorder) {
        this(registry, properties, validator, permissionEvaluator, (RateLimiter) rateLimiter,
                redactor, recorder, null);
    }

    /**
     * P12 构造器：限流门面（分布式/单机自动路由）+ 审计服务。
     *
     * @param registry            注册中心
     * @param properties          配置
     * @param validator           入参校验器
     * @param permissionEvaluator 权限判定器
     * @param rateLimiter         限流门面
     * @param redactor            脱敏器
     * @param recorder            埋点收集器
     * @param auditService        审计服务（可空）
     */
    public ToolInvocationAspect(ToolRegistry registry, ToolProperties properties,
                                ToolArgumentValidator validator,
                                ToolPermissionEvaluator permissionEvaluator,
                                RateLimiter rateLimiter,
                                ToolRedactor redactor,
                                ToolCallRecorder recorder,
                                ToolAuditService auditService) {
        this.registry = registry;
        this.properties = properties;
        this.validator = validator;
        this.permissionEvaluator = permissionEvaluator;
        this.rateLimiter = rateLimiter;
        this.redactor = redactor;
        this.recorder = recorder;
        this.auditService = auditService;
        this.metricsSink = null;
    }

    /**
     * P30 构造器：追加指标出口（toolkit 不直接依赖 Micrometer）。
     *
     * @param registry            注册中心
     * @param properties          配置
     * @param validator           入参校验器
     * @param permissionEvaluator 权限判定器
     * @param rateLimiter         限流门面
     * @param redactor            脱敏器
     * @param recorder            埋点收集器
     * @param auditService        审计服务（可空）
     * @param metricsSink         指标出口（可空）
     */
    public ToolInvocationAspect(ToolRegistry registry, ToolProperties properties,
                                ToolArgumentValidator validator,
                                ToolPermissionEvaluator permissionEvaluator,
                                RateLimiter rateLimiter,
                                ToolRedactor redactor,
                                ToolCallRecorder recorder,
                                ToolAuditService auditService,
                                ToolMetricsSink metricsSink) {
        this.registry = registry;
        this.properties = properties;
        this.validator = validator;
        this.permissionEvaluator = permissionEvaluator;
        this.rateLimiter = rateLimiter;
        this.redactor = redactor;
        this.recorder = recorder;
        this.auditService = auditService;
        this.metricsSink = metricsSink;
    }

    /**
     * 环绕通知。
     *
     * @param pjp 连接点
     * @return 工具返回值
     * @throws Throwable 标准工具异常或原异常
     */
    @Around("@annotation(dev.langchain4j.agent.tool.Tool)")
    public Object around(ProceedingJoinPoint pjp) throws Throwable {
        Method method = ((MethodSignature) pjp.getSignature()).getMethod();
        ToolDescriptor descriptor = registry.findByMethod(method);
        if (descriptor == null) {
            return pjp.proceed();
        }
        String tool = descriptor.name();
        String user = currentUser();
        Map<String, Object> args = argumentsOf(descriptor, pjp.getArgs());
        String inputSummary = redactor.summarizeArgs(descriptor, args);
        long start = System.nanoTime();
        log.info("[ToolCall] start tool={} user={} args={}", tool, user, inputSummary);
        try {
            if (!registry.enabled() || !registry.isToolEnabled(descriptor)) {
                throw new ToolExecutionException(tool, ToolErrorType.TOOL_DISABLED,
                        "工具 " + tool + " 已被配置关闭，请改用纯文本回答");
            }
            validator.validate(descriptor, args);
            permissionEvaluator.check(descriptor, properties.allowedUsers(tool), user, args);
            if (!rateLimiter.tryAcquire(descriptor, user, properties)) {
                throw new ToolExecutionException(tool, ToolErrorType.RATE_LIMITED,
                        "工具 " + tool + " 调用过于频繁（限流 " + rateLimiter.limitOf(descriptor, properties)
                                + " 次/分钟），请稍后重试");
            }
            Object result = pjp.proceed();
            long cost = elapsedMs(start);
            String outputSummary = redactor.summarizeResult(result);
            log.info("[ToolCall] end tool={} user={} ok=true cost={}ms result={}", tool, user, cost, outputSummary);
            ToolCallRecord record = new ToolCallRecord(MDC.get("traceId"), sessionId(), tool, user, true,
                    null, null, inputSummary, outputSummary, cost, System.currentTimeMillis());
            recorder.record(record);
            audit(record);
            metrics(record, args);
            return result;
        } catch (Throwable t) {
            ToolExecutionException tee = ToolExceptionMapper.map(tool, t);
            long cost = elapsedMs(start);
            log.warn("[ToolCall] end tool={} user={} ok=false cost={}ms type={} message={} args={}",
                    tool, user, cost, tee.errorType().code(), tee.getMessage(), inputSummary);
            ToolCallRecord record = new ToolCallRecord(MDC.get("traceId"), sessionId(), tool, user, false,
                    tee.errorType().code(), tee.getMessage(), inputSummary, "", cost,
                    System.currentTimeMillis());
            recorder.record(record);
            audit(record);
            metrics(record, args);
            throw tee;
        }
    }

    /**
     * P30：回调指标出口（工具名/租户/空间/成功状态/错误类型/耗时）。
     * 未装配实现或回调异常一律吞掉，不影响工具返回。
     *
     * @param record 埋点
     * @param args   工具入参
     */
    private void metrics(ToolCallRecord record, Map<String, Object> args) {
        if (metricsSink == null) {
            return;
        }
        Object space = args == null ? null : args.get("spaceId");
        if (space == null || space.toString().isBlank()) {
            space = args == null ? null : args.get("kbId");
        }
        String spaceId = space == null || space.toString().isBlank() ? "unknown" : space.toString().trim();
        try {
            metricsSink.onToolCall(record.tool(), TenantContext.currentTenant(), spaceId,
                    record.ok(), record.errorType(), record.latencyMs());
        } catch (RuntimeException ex) {
            log.debug("[ToolCall] 指标回调跳过 tool={}: {}", record.tool(), ex.getMessage());
        }
    }

    /**
     * 审计埋点（P12）：异步落库，异常在服务内部吞掉，绝不影响工具返回。
     *
     * @param record 埋点
     */
    private void audit(ToolCallRecord record) {
        if (auditService != null) {
            auditService.publish(record);
        }
    }

    /**
     * 反射入参 → 参数名映射（顺序与方法签名一致，-parameters 已开启）。
     *
     * @param descriptor 工具
     * @param args       实参
     * @return 有序 Map
     */
    private Map<String, Object> argumentsOf(ToolDescriptor descriptor, Object[] args) {
        Map<String, Object> map = new LinkedHashMap<>();
        List<String> names = descriptor.paramNames();
        for (int i = 0; i < names.size(); i++) {
            map.put(names.get(i), args != null && i < args.length ? args[i] : null);
        }
        return map;
    }

    /**
     * 取当前用户（缺省 alice，与 UserContext 契约一致）。
     *
     * @return 用户 ID
     */
    private String currentUser() {
        try {
            String user = UserContext.currentUserId();
            return user == null || user.isBlank() ? null : user;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * 取 MDC 中的会话 ID。
     *
     * @return 会话 ID；无则 null
     */
    private Long sessionId() {
        String raw = MDC.get(MDC_SESSION);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /**
     * 纳秒转毫秒。
     *
     * @param startNanos 起始纳秒
     * @return 耗时毫秒
     */
    private long elapsedMs(long startNanos) {
        return Math.max(0, (System.nanoTime() - startNanos) / 1_000_000L);
    }
}
