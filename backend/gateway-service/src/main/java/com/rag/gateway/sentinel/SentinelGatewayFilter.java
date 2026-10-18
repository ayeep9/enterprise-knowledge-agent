package com.rag.gateway.sentinel;

import com.alibaba.csp.sentinel.Entry;
import com.alibaba.csp.sentinel.SphU;
import com.alibaba.csp.sentinel.context.ContextUtil;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * ============================================================================
 * P5-B Sentinel 入口限流过滤器（gateway 入口 HTTP QPS 限流，覆盖普通请求 + SSE 长连接）
 * ----------------------------------------------------------------------------
 * 实现方式：自实现 OncePerRequestFilter，用 sentinel-core 的 SphU.entry(resource) 包裹请求。
 * 这样不依赖 sentinel-web-servlet 适配包（Boot3 jakarta 适配版本在镜像不可用），只用已在 classpath
 * 的 sentinel-core；resource 名 = 请求路径（/api/chat/stream 作为独立 SSE 规则项）。
 *
 * 开关：sentinel.enabled（默认 true）。false 时本过滤器不装配，业务与 P5-A 完全一致。
 * 规则：flow/degrade 规则从 Nacos（spring.cloud.sentinel.datasource）动态加载，禁止硬编码。
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
@ConditionalOnProperty(name = "sentinel.enabled", havingValue = "true", matchIfMissing = true)
public class SentinelGatewayFilter extends OncePerRequestFilter {

    /**
     * 启动加载类路径种子规则 sentinel-rules.json。
     * 说明：生产规则应来自 Nacos（spring.cloud.sentinel.datasource 已接线，dataId=rag-gateway-flow-rules.json），
     * 类路径种子仅作本地兜底，保证离线/演示时限流可即时生效；Nacos 规则为动态覆盖源。
     */
    @PostConstruct
    public void loadSeedRules() {
        try (InputStream in = new ClassPathResource("sentinel-rules.json").getInputStream()) {
            List<FlowRule> rules = new ObjectMapper().readValue(in,
                    new ObjectMapper().getTypeFactory().constructCollectionType(List.class, FlowRule.class));
            FlowRuleManager.loadRules(rules);
            log.info("[Sentinel] 种子限流规则加载 {} 条：{}", rules.size(),
                    rules.stream().map(FlowRule::getResource).toList());
        } catch (Exception e) {
            log.warn("[Sentinel] 种子规则加载失败（不影响启动）：{}", e.getMessage());
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String path = request.getRequestURI();
        // 仅限流 /api/** 业务入口；静态资源/健康检查/内部端点不纳入
        if (path == null || !path.startsWith("/api/")) {
            chain.doFilter(request, response);
            return;
        }
        // 资源名 = URL（SSE 路径天然独立成一条规则项）
        String resource = path;
        Entry entry = null;
        try {
            ContextUtil.enter(resource, "gateway");
            entry = SphU.entry(resource);
            chain.doFilter(request, response);
        } catch (BlockException ex) {
            // 被限流/熔断：按链路类型下发规范报文
            handleBlocked(request, response, ex);
        } finally {
            if (entry != null) {
                entry.exit();
            }
            ContextUtil.exit();
        }
    }

    /** 被拦截的统一响应：SSE 发 error 事件，普通请求回标准化 JSON。 */
    private void handleBlocked(HttpServletRequest request, HttpServletResponse response, BlockException ex)
            throws IOException {        String path = request.getRequestURI();
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        if (path.contains("/api/chat/stream")) {
            // SSE 链路：向前端下发 error 事件，禁止静默断开
            response.setContentType("text/event-stream;charset=UTF-8");
            response.getWriter().write("event:error\n");
            response.getWriter().write("data:{\"error\":\"SSE 连接已被限流，请稍后重试\",\"code\":\"FLOW_BLOCKED\"}\n\n");
            response.getWriter().flush();
        } else {
            response.setContentType("application/json;charset=UTF-8");
            response.setStatus(200); // 与既有统一报文风格一致，业务码区分
            response.getWriter().write("{\"code\":4299,\"message\":\"请求过于频繁，已被限流/熔断降级\",\"data\":null}");
            response.getWriter().flush();
        }
        log.warn("[Sentinel] 触发限流/熔断 path={} ex={}", path, ex.getClass().getSimpleName());
    }
}
