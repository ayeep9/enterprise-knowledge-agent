package com.rag.agent.service.obs;

import com.rag.agent.common.IdGenerator;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;

/**
 * ============================================================================
 * 全链路追踪过滤器 TraceFilter（P3 可观测：MDC traceId 贯穿日志）
 * ----------------------------------------------------------------------------
 * 职责：
 *   每个 HTTP 请求生成（或透传）一个 traceId 并放入 SLF4J MDC：
 *     1. 优先读取请求头 X-Trace-Id（网关/上游透传，演示用）；
 *     2. 缺失则 {@link IdGenerator#traceId()} 新生成；
 *   日志 pattern 注入 [%X{traceId}]（application.yml logging.pattern.level），
 *   使 LLM 调用、工具执行、DB 写库的日志都能按 traceId 串联排查。
 *
 * 执行顺序：在 UserContextFilter（HIGHEST_PRECEDENCE）之后、业务 Controller 之前。
 *
 * 演示代码（Demo）：traceId 仅日志与响应体使用，不上报任何 APM；
 * 生产推荐写法（Prod）：
 *   - 接 Micrometer Tracing / OpenTelemetry，traceId 透传给 LLM/DB/Redis 客户端；
 *   - 异步线程池场景用 Tracer 上下文传递（MDC 不跨线程）；
 *   - traceId 写入响应头 X-Trace-Id 供前端排查。
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class TraceFilter extends OncePerRequestFilter {

    /** MDC key 名称（与日志 pattern 中的 %X{traceId} 对齐） */
    public static final String MDC_KEY = "traceId";

    /** 上游透传请求头名 */
    public static final String HEADER = "X-Trace-Id";

    /**
     * 过滤逻辑：解析/生成 traceId → MDC 放入 → 放行 → finally 清理 MDC。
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
        String traceId = request.getHeader(HEADER);
        if (traceId == null || traceId.isBlank()) {
            // 演示代码：无上游 trace 则本次请求新建（32 位十六进制）
            traceId = IdGenerator.traceId();
        }
        try {
            MDC.put(MDC_KEY, traceId);
            // 同时写响应头，前端/调用方拿到后可在下轮请求回传以串联会话级日志
            response.setHeader(HEADER, traceId);
            chain.doFilter(request, response);
        } finally {
            // 必须清理：Tomcat 线程复用，否则 traceId 会串到下一个请求
            MDC.remove(MDC_KEY);
        }
    }
}
