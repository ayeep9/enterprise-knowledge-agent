package com.rag.gateway.stream;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.bridge.langchain4j.stream.StreamRouteProperties;
import com.rag.common.ApiResponse;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ============================================================================
 * P16 旧流式路由过滤器 StreamLegacyRouteFilter
 * ----------------------------------------------------------------------------
 * 目标（门禁①）：新旧流式接口共存且互不干扰——
 *   ai.agent.stream.legacy-route.enabled=true（默认）：/api/chat/stream 原样放行，
 *       P5-C 旧逻辑（local/remote、混合检索、审批等）零改动；
 *   =false：在过滤器最外层直接返回 503 + JSON 降级提示（不进入旧 Controller，
 *       不触发旧链路的检索/模型调用），提示文案可由 Nacos 配置。
 *
 * 为什么放在过滤器而不是改 Controller：硬性约束要求旧接口「代码零修改」，
 * 过滤器属于新增旁路，删除本类即可完全回到 P15 基线。
 *
 * 顺序：TraceFilter(+10) 之后，确保降级响应同样带 X-Trace-Id 响应头；
 * 热刷新：每次请求读取 StreamRouteProperties（Nacos 重绑定即生效，门禁④）。
 * ============================================================================
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class StreamLegacyRouteFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(StreamLegacyRouteFilter.class);

    /** 旧版流式接口路径（精确匹配，不做前缀匹配，避免误伤 /api/chat/stream/xxx 之外的接口）。 */
    public static final String LEGACY_PATH = "/api/chat/stream";

    /** 关闭旧路由时的业务码（与 P14/P15 参数类错误一致）。 */
    public static final int DISABLED_CODE = 6501;

    private final StreamRouteProperties properties;

    private final ObjectMapper objectMapper;

    private final AtomicLong rejected = new AtomicLong();

    public StreamLegacyRouteFilter(StreamRouteProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !LEGACY_PATH.equals(request.getServletPath());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (properties.legacyRouteEnabled()) {
            chain.doFilter(request, response);
            return;
        }
        long count = rejected.incrementAndGet();
        String message = properties.getLegacyRoute().getFallbackMessage();
        log.warn("[StreamRoute] 旧流式接口已关闭 legacy-route.enabled=false path={} traceId={} rejected={}",
                LEGACY_PATH, response.getHeader("X-Trace-Id"), count);
        response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        response.setContentType("application/json;charset=UTF-8");
        response.setCharacterEncoding("UTF-8");
        ApiResponse<Map<String, Object>> body = ApiResponse.fail(DISABLED_CODE, message);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("fallback", "/internal/agent/stream/chat");
        data.put("legacyRouteEnabled", false);
        data.put("retryable", true);
        data.put("alertLevel", "INFO");
        body.setData(data);
        objectMapper.writeValue(response.getWriter(), body);
    }

    /**
     * 已拦截的旧流请求数（供 /internal/stream-debug/status 观测）。
     *
     * @return 计数
     */
    public long rejectedCount() {
        return rejected.get();
    }
}
