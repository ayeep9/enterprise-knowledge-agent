package com.rag.gateway.ops;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 停机期间拒绝新业务请求（health/prometheus/ops 端点保持可用，便于看门狗观测）。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class GracefulShutdownFilter extends OncePerRequestFilter {

    private final GracefulShutdownManager shutdownManager;

    public GracefulShutdownFilter(GracefulShutdownManager shutdownManager) {
        this.shutdownManager = shutdownManager;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri == null
                || uri.startsWith("/actuator/")
                || uri.startsWith("/api/ops/")
                || uri.startsWith("/api/health")
                || uri.equals("/error");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (!shutdownManager.isDraining()) {
            filterChain.doFilter(request, response);
            return;
        }
        response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json;charset=UTF-8");
        response.setHeader("Retry-After", "5");
        response.getWriter().write("{\"code\":5030,\"message\":\"服务正在优雅停机，请稍后重试\",\"data\":null}");
    }
}
