package com.rag.gateway.sentinel;

import com.alibaba.csp.sentinel.Entry;
import com.alibaba.csp.sentinel.SphU;
import com.alibaba.csp.sentinel.context.ContextUtil;
import com.alibaba.csp.sentinel.datasource.ReadableDataSource;
import com.alibaba.csp.sentinel.datasource.nacos.NacosDataSource;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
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
import java.util.Properties;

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

    /** Nacos 地址（与本项目既有 Nacos 一致；auth.enabled=false，SDK 匿名订阅） */
    @Value("${sentinel.nacos.server-addr:127.0.0.1:18848}")
    private String nacosServerAddr;
    private static final String GROUP = "SENTINEL_GROUP";
    private final ObjectMapper om = new ObjectMapper();

    /**
     * 规则加载（真实 NacosDataSource，动态推送）：
     *   flow  ← Nacos dataId rag-gateway-flow-rules.json
     *   degrade ← Nacos dataId rag-gateway-degrade-rules.json
     * Nacos 不可达/无配置时回退类路径 sentinel-rules.json（仅限流兜底，不冒充 Nacos 加载）。
     */
    @PostConstruct
    public void loadRules() {
        Properties props = new Properties();
        props.setProperty("serverAddr", nacosServerAddr);
        // 限流规则：Nacos 动态源
        com.alibaba.csp.sentinel.datasource.Converter<String, List<FlowRule>> flowConv =
                source -> parse(source, FlowRule.class);
        ReadableDataSource<String, List<FlowRule>> flowDs = new NacosDataSource(props, GROUP,
                "rag-gateway-flow-rules.json", flowConv);
        FlowRuleManager.register2Property(flowDs.getProperty());
        // 熔断规则：Nacos 动态源
        com.alibaba.csp.sentinel.datasource.Converter<String, List<DegradeRule>> degConv =
                source -> parse(source, DegradeRule.class);
        ReadableDataSource<String, List<DegradeRule>> degradeDs = new NacosDataSource(props, GROUP,
                "rag-gateway-degrade-rules.json", degConv);
        DegradeRuleManager.register2Property(degradeDs.getProperty());
        log.info("[Sentinel] Nacos 规则数据源就绪 server={} flow=rag-gateway-flow-rules.json degrade=rag-gateway-degrade-rules.json",
                nacosServerAddr);
        // 类路径兜底：仅当 Nacos 当前无任何规则时补一个本地种子，避免空规则
        if (FlowRuleManager.getRules() == null || FlowRuleManager.getRules().isEmpty()) {
            try (InputStream in = new ClassPathResource("sentinel-rules.json").getInputStream()) {
                List<FlowRule> seed = om.readValue(in,
                        om.getTypeFactory().constructCollectionType(List.class, FlowRule.class));
                FlowRuleManager.loadRules(seed);
                log.info("[Sentinel] Nacos 暂无规则，加载类路径兜底种子 {} 条", seed.size());
            } catch (Exception e) {
                log.warn("[Sentinel] 兜底种子加载失败：{}", e.getMessage());
            }
        }
    }

    /** JSON 文本 → Sentinel 规则列表（空串按空规则）。 */
    private <T> List<T> parse(String source, Class<T> type) {
        try {
            if (source == null || source.isBlank()) return List.of();
            return om.readValue(source, om.getTypeFactory().constructCollectionType(List.class, type));
        } catch (Exception e) {
            log.warn("[Sentinel] 规则 JSON 解析失败按空处理：{}", e.getMessage());
            return List.of();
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
