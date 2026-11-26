package com.rag.common.tenant;

/**
 * 租户请求头（P30）：网关向内部服务传播租户上下文。
 */
public final class TenantHeaders {

    /** 内部调用租户头。 */
    public static final String HEADER = "X-Tenant-Id";

    private TenantHeaders() {
    }
}
