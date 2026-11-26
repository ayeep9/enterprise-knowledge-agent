package com.rag.gateway.feign;

import com.rag.common.internal.InternalAuthFilter;
import com.rag.common.tenant.TenantContext;
import com.rag.common.tenant.TenantHeaders;
import feign.RequestInterceptor;
import feign.RequestTemplate;
import io.seata.core.context.RootContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * P4-1 gateway Feign 出站拦截器：所有 gateway→agent/rag 的 /internal 调用自动带 X-Internal-Token。
 * ----------------------------------------------------------------------------
 * 演示（Demo）：静态 token；生产推荐（Prod）：mTLS / 服务身份签名。
 */
@Component
public class GatewayFeignConfig implements RequestInterceptor {

    @Value("${rag.internal.token:rag-internal-2026}")
    private String token;

    @Override
    public void apply(RequestTemplate t) {
        t.header(InternalAuthFilter.HEADER, token);
        // P30：租户上下文跨服务传播（下游 TenantHeaderFilter 还原）
        t.header(TenantHeaders.HEADER, TenantContext.currentTenant());
        // P4-2：Seata XID 跨 Feign 传播
        String xid = RootContext.getXID();
        if (xid != null && !xid.isBlank()) {
            t.header("TX_XID", xid);
        }
    }
}
