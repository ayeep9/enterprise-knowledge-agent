package com.rag.gateway.context;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * ============================================================================
 * 知识空间请求头 → MDC（P31 / D新-2）
 * ----------------------------------------------------------------------------
 * 网关的 SLO 规则匹配已经使用 X-Kb-Id 作为空间维度，但该值此前只停留在
 * SloRequestContext，没有进入 MDC；工具调用埋点读取不到空间，Grafana 上
 * space 标签长期是 unknown。
 *
 * 这里把请求头写入 MDC（key=kbId），由 agent-service 的 ToolSpaceResolver
 * 作为第二优先级来源；没有该头（独立审批、非空间请求）时保持原行为，
 * 一律回退 unknown，不影响接口。
 * ============================================================================
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class SpaceMdcFilter extends OncePerRequestFilter {

    /** 空间请求头，与 SLO 规则匹配使用同一个头。 */
    public static final String HEADER = "X-Kb-Id";

    /** MDC key，与 ToolSpaceResolver.MDC_KB 保持一致。 */
    public static final String MDC_KB = "kbId";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String kbId = request.getHeader(HEADER);
        if (kbId == null || kbId.isBlank()) {
            chain.doFilter(request, response);
            return;
        }
        MDC.put(MDC_KB, kbId.trim());
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove(MDC_KB);
        }
    }
}
