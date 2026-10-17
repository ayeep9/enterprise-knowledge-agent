package com.rag.common.internal;

import io.seata.core.context.RootContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * ============================================================================
 * P4-2 Seata XID 入站绑定过滤器（每个被远程调用的 RM 服务都需要）
 * ----------------------------------------------------------------------------
 * Feign 出站拦截器把全局事务 XID 写入请求头 TX_XID；本过滤器在服务端收到请求时
 * 把 XID 绑定到当前线程 RootContext，使本服务的数据源代理加入全局事务分支。
 * 请求结束解绑，避免线程池复用串号。
 *
 * 开关 rag.seata.enabled（默认 false）：Seata 未启用时不注册，业务零影响（降级路径）。
 * Demo：静态 XID 头透传；Prod：配合 mTLS 校验调用方身份后再绑定。
 */
@Component
@ConditionalOnProperty(name = "rag.seata.enabled", havingValue = "true")
public class SeataXidFilter extends OncePerRequestFilter {

    /** Seata 标准 XID 请求头（io.seata.core.context.RootContext.KEY_XID） */
    public static final String TX_XID_HEADER = "TX_XID";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String xid = request.getHeader(TX_XID_HEADER);
        boolean bound = false;
        try {
            if (xid != null && !xid.isBlank() && RootContext.getXID() == null) {
                RootContext.bind(xid);
                bound = true;
            }
            chain.doFilter(request, response);
        } finally {
            if (bound) {
                RootContext.unbind();
            }
        }
    }
}
