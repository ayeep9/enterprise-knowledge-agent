package com.rag.gateway.sentinel;

import com.alibaba.csp.sentinel.slots.block.flow.FlowRule;
import com.alibaba.csp.sentinel.slots.block.flow.FlowRuleManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P5-B SentinelGatewayFilter 单测：
 *  - 未超阈值 → 放行（chain 执行）
 *  - 超阈值 → 返回规范 4299 报文
 *  - SSE 路径超阈值 → 下发 event:error（非静默断）
 * 注意：用 sentinel-core 静态规则管理器，resource=请求路径。
 */
class SentinelGatewayFilterTest {

    private final SentinelGatewayFilter filter = new SentinelGatewayFilter();

    @AfterEach
    void clear() {
        FlowRuleManager.loadRules(List.of());
    }

    @Test
    void underThreshold_passesThrough() throws Exception {
        // 阈值宽松（100 QPS），请求应放行
        FlowRule r = new FlowRule("/api/test");
        r.setCount(100);
        r.setGrade(1);
        FlowRuleManager.loadRules(List.of(r));

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/test");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        boolean[] chainCalled = {false};
        filter.doFilter(req, resp, (a, b) -> chainCalled[0] = true);
        assertTrue(chainCalled[0], "未超阈值应放行");
        assertEquals(200, resp.getStatus());
    }

    @Test
    void overThreshold_returns4299() throws Exception {
        // 阈值 0 → 全部拒绝
        FlowRule r = new FlowRule("/api/test");
        r.setCount(0);
        r.setGrade(1);
        FlowRuleManager.loadRules(List.of(r));

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/test");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        boolean[] chainCalled = {false};
        filter.doFilter(req, resp, (a, b) -> chainCalled[0] = true);
        assertFalse(chainCalled[0], "超阈值不应进业务");
        assertTrue(resp.getContentAsString().contains("4299"),
                "应返回规范限流报文，实际=" + resp.getContentAsString());
    }

    @Test
    void sseBlocked_sendsErrorEvent_notSilent() throws Exception {
        FlowRule r = new FlowRule("/api/chat/stream");
        r.setCount(0);
        r.setGrade(1);
        FlowRuleManager.loadRules(List.of(r));

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/chat/stream");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        filter.doFilter(req, resp, (a, b) -> {});
        String body = resp.getContentAsString();
        assertTrue(body.contains("event:error"), "SSE 超限应下发 error 事件，实际=" + body);
        assertTrue(body.contains("FLOW_BLOCKED"));
        assertEquals("text/event-stream;charset=UTF-8", resp.getContentType());
    }
}
