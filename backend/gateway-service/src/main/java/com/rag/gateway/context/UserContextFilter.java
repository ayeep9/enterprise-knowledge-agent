package com.rag.gateway.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.common.ApiResponse;
import com.rag.common.BizException;
import com.rag.common.context.UserContext;
import com.rag.common.tenant.TenantContext;
import com.rag.common.tenant.TenantProperties;
import com.rag.gateway.auth.AuthService;
import com.rag.gateway.auth.TokenSession;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.slf4j.MDC;

import java.io.IOException;
import java.util.List;

/**
 * ============================================================================
 * 用户身份过滤器 UserContextFilter（P1 项1：认证收敛）
 * ----------------------------------------------------------------------------
 * 身份解析优先级（演示→生产过渡方案）：
 *   1) X-Auth-Token（新）：AuthService 查 Redis（auth:token:{token} → userId），
 *      命中即写入 UserContext；token 存在但查不到 → 401（TOKEN_INVALID/TOKEN_EXPIRED）。
 *   2) X-User-Id（@Deprecated）：token 缺失时回退兼容，打印 warn 日志；
 *      生产推荐写法（Prod）：彻底移除该回退，只认 X-Auth-Token / JWT。
 *   3) 两者都无 → 401（UNAUTHORIZED）。
 *
 * 白名单（不校验身份，直接放行）：
 *   - POST /api/auth/login（登录本身）；
 *   - GET  /api/health（健康检查，k8s liveness 不带 token）；
 *   - /actuator/**、/swagger-ui/**、/v3/api-docs/**、静态页面（/、/index.html、/css/**、/js/**）；
 *   - CORS 预检 OPTIONS。
 *
 * 注意：Filter 抛出的异常不会被 @RestControllerAdvice 捕获，故认证失败时
 *      直接在过滤器里写 HTTP 401 + ApiResponse JSON（与全局异常处理器同一结构）。
 *
 * 生产推荐写法（Prod）：本过滤器替换为 Spring Security 过滤器链，
 *   ThreadLocal 改由 SecurityContextHolder 承载，finally 清理语义保留。
 */
@Slf4j
@Order(Ordered.HIGHEST_PRECEDENCE)
@Component
public class UserContextFilter extends OncePerRequestFilter {

    /** 认证服务（Redis token 解析） */
    private final AuthService authService;

    /** 统一响应序列化 */
    private final ObjectMapper objectMapper;

    /** P30：租户配置（Nacos 热刷新） */
    private final TenantProperties tenantProperties;

    /** 免认证白名单（前缀匹配） */
    private static final List<String> WHITELIST_PREFIXES = List.of(
            "/api/health",
            "/actuator",
            "/swagger-ui",
            "/v3/api-docs",
            "/css/",
            "/js/",
            // P27：Prometheus Alertmanager webhook 与指标运维接口（无用户会话），
            // 安全由 InternalAuthFilter 的 X-Internal-Token 统一兜底
            "/internal/agent/metrics",
            "/internal/agent/metrics/",
            // P28：模型池运维接口（内部 token 兜底，无用户会话）
            "/internal/model-pool",
            "/internal/model-pool/",
            // P32：部署运维接口（status/drain），安全由 OpsController 的 X-Internal-Token 校验
            "/api/ops/deploy"
    );

    /** 免认证精确路径 */
    private static final List<String> WHITELIST_EXACT = List.of(
            "/",
            "/index.html",
            "/favicon.ico"
    );

    /**
     * Spring 构造注入。
     *
     * @param authService   认证服务
     * @param objectMapper  ObjectMapper（写 401 JSON）
     * @param tenantProperties P30 租户配置
     */
    public UserContextFilter(AuthService authService, ObjectMapper objectMapper, TenantProperties tenantProperties) {
        this.authService = authService;
        this.objectMapper = objectMapper;
        this.tenantProperties = tenantProperties;
    }

    /**
     * 过滤逻辑：白名单放行 → X-Auth-Token 优先解析 → deprecated X-User-Id 回退 → 401。
     *
     * @param request  HTTP 请求
     * @param response HTTP 响应
     * @param chain    过滤链
     * @throws ServletException Servlet 异常
     * @throws IOException      IO 异常
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String path = request.getRequestURI();
        try {
            // P30：白名单/未认证请求也先落到默认租户，避免 Hibernate 解析器拿到 null
            applyTenant(tenantProperties.getDefaultTenant());
            // 0) CORS 预检 / 白名单路径直接放行（不写 UserContext）
            if ("OPTIONS".equalsIgnoreCase(request.getMethod()) || isWhitelisted(path)) {
                chain.doFilter(request, response);
                return;
            }

            // 1) X-Auth-Token 优先（无效/过期 → 直接 401，不进入 Controller）
            String token = request.getHeader("X-Auth-Token");
            if (token != null && !token.isBlank()) {
                try {
                    // R2 阶段B-B2：resolve 时同时校验设备指纹（X-Device-Fingerprint）与客户端 IP，
                    // IP 按 X-Forwarded-For 首跳解析（代理部署注意，见 AuthService.clientIp 注释）。
                    String fp = request.getHeader("X-Device-Fingerprint");
                    String clientIp = AuthService.clientIp(request);
                    TokenSession session = authService.resolveSession(token.trim(), fp, clientIp);
                    UserContext.set(session.userId());
                    applyTenant(session.tenantId());
                } catch (BizException e) {
                    // Filter 层异常不会被 @RestControllerAdvice 捕获，这里直接写 401 JSON
                    log.info("[UserContextFilter] 认证失败 path={}, code={}, msg={}", path, e.getErrorCode().getCode(), e.getMessage());
                    writeUnauthorized(response, e.getErrorCode(), e.getMessage());
                    return;
                }
                chain.doFilter(request, response);
                return;
            }

            // 2) @Deprecated 回退：X-User-Id（无 token 时兼容老前端/Postman）
            String legacyUserId = request.getHeader("X-User-Id");
            if (legacyUserId != null && !legacyUserId.isBlank()) {
                // 演示代码（Demo）：打印 warn，提醒调用方尽快迁移到 X-Auth-Token；
                // 生产推荐写法（Prod）：删除整个回退分支，缺 token 一律 401
                log.warn("[UserContextFilter] 使用 @Deprecated 兼容头 X-User-Id={} 访问 {}，请改用 POST /api/auth/login 换取 X-Auth-Token",
                        legacyUserId, path);
                UserContext.set(legacyUserId.trim());
                applyTenant(tenantProperties.getDefaultTenant());
                chain.doFilter(request, response);
                return;
            }

            // 3) 两者都无 → 401
            writeUnauthorized(response, com.rag.common.ErrorCode.UNAUTHORIZED,
                    "未携带 X-Auth-Token（演示兼容头 X-User-Id 已废弃）");
        } finally {
            // 必须清理：Tomcat 线程复用，否则下一个请求会读到上一个用户/租户
            UserContext.clear();
            TenantContext.clear();
            MDC.remove("tenant_id");
        }
    }

    /**
     * 写入租户上下文与 MDC（P30）。
     *
     * @param tenantId token 中的租户；为空回退默认租户
     */
    private void applyTenant(String tenantId) {
        String id = (tenantId == null || tenantId.isBlank())
                ? tenantProperties.getDefaultTenant() : tenantId.trim();
        boolean enabled = tenantProperties.isEnabled() && tenantProperties.isGrayscale(id);
        boolean desensitize = tenantProperties.isDesensitizeEnabled(id);
        TenantContext.set(id, enabled, desensitize);
        MDC.put("tenant_id", id);
    }

    /**
     * 判断路径是否在白名单。
     *
     * @param path 请求 URI
     * @return true = 免认证
     */
    private boolean isWhitelisted(String path) {
        if (WHITELIST_EXACT.contains(path)) {
            return true;
        }
        // 登录端点：POST /api/auth/login 放行；/api/auth/me、/api/auth/logout 仍需 token
        if ("/api/auth/login".equals(path)) {
            return true;
        }
        for (String prefix : WHITELIST_PREFIXES) {
            if (path.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 写 401 响应（HTTP 401 + ApiResponse JSON body，与全局异常处理器结构一致）。
     *
     * @param response HTTP 响应
     * @param code     业务错误码
     * @param message  错误描述
     * @throws IOException 写 body 失败
     */
    private void writeUnauthorized(HttpServletResponse response, com.rag.common.ErrorCode code,
                                   String message) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(objectMapper.writeValueAsString(ApiResponse.fail(code.getCode(), message)));
    }

}