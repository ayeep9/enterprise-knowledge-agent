package com.rag.gateway.tenant;

import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import com.rag.common.tenant.TenantContext;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 租户 MVC 拦截器（P30）：把 UserContextFilter 已解析的 tenantId 写入 MDC，
 * 并在请求结束时清理，保证 Controller/Service 日志都带 tenant_id。
 */
@Component
public class TenantInterceptor implements HandlerInterceptor {

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        MDC.put("tenant_id", TenantContext.currentTenant());
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler,
                                Exception ex) {
        MDC.remove("tenant_id");
    }
}