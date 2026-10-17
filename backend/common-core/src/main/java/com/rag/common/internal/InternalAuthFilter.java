package com.rag.common.internal;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * ============================================================================
 * P4-1 内部调用鉴权过滤器（/internal/** 静态 token）
 * ----------------------------------------------------------------------------
 * 演示（Demo）：服务间调用带固定头 X-Internal-Token，值 = rag.internal.token（默认 rag-internal-2026）。
 * 生产推荐（Prod）：换成 mTLS 双向证书 + 服务身份签名；token 走 Nacos 加密配置。
 * 仅拦截 /internal/ 前缀；/api/** 仍走用户 X-Auth-Token 体系，互不干扰。
 */
@Slf4j
@Component
@ConditionalOnWebApplication
public class InternalAuthFilter extends OncePerRequestFilter {

    /** 约定的内部请求头名 */
    public static final String HEADER = "X-Internal-Token";

    /** 期望的内部 token（与调用方 Feign 拦截器写入值一致） */
    @Value("${rag.internal.token:rag-internal-2026}")
    private String expectedToken;

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String path = request.getRequestURI();
        if (path != null && path.startsWith("/internal/")) {
            String token = request.getHeader(HEADER);
            if (token == null || !expectedToken.equals(token)) {
                log.warn("[InternalAuth] 拒绝内部调用 path={} remote={} token={}",
                        path, request.getRemoteAddr(), token == null ? "<none>" : "***");
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write("{\"code\":401,\"message\":\"internal token missing/invalid\"}");
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
