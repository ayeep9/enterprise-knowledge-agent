package com.rag.common.tenant;

import java.io.IOException;

import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;

/**
 * 内部调用租户上下文过滤器（P30）：仅对 /internal/** 生效，读取网关注入的 X-Tenant-Id。
 *
 * <p>外部请求不读取该头，避免客户端伪造租户；网关自身由 UserContextFilter 从 token 解析。</p>
 */
@Component
@RequiredArgsConstructor
@ConditionalOnWebApplication
public class TenantHeaderFilter extends OncePerRequestFilter {

    private final TenantProperties properties;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        String tenantId = request.getHeader(TenantHeaders.HEADER);
        boolean applied = path != null && path.startsWith("/internal/")
                && tenantId != null && !tenantId.isBlank();
        if (applied) {
            boolean enabled = properties.isEnabled() && properties.isGrayscale(tenantId);
            TenantContext.set(tenantId, enabled, properties.isDesensitizeEnabled(tenantId));
            MDC.put("tenant_id", tenantId);
        }
        try {
            chain.doFilter(request, response);
        } finally {
            if (applied) {
                TenantContext.clear();
                MDC.remove("tenant_id");
            }
        }
    }
}
