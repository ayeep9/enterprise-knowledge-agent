package com.rag.gateway.context;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import jakarta.servlet.FilterChain;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * P31 / D新-2：X-Kb-Id → MDC 过滤器单测。
 */
class SpaceMdcFilterTest {

    private final SpaceMdcFilter filter = new SpaceMdcFilter();

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    @Test
    void headerIsVisibleInsideChainAndClearedAfter() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/chat/stream");
        request.addHeader(SpaceMdcFilter.HEADER, "  kb-alice  ");
        AtomicReference<String> seen = new AtomicReference<>();
        FilterChain chain = (req, res) -> seen.set(MDC.get(SpaceMdcFilter.MDC_KB));

        filter.doFilter(request, new MockHttpServletResponse(), chain);

        assertEquals("kb-alice", seen.get());
        assertNull(MDC.get(SpaceMdcFilter.MDC_KB), "请求结束后必须清理，避免线程池串味");
    }

    @Test
    void missingHeaderKeepsOuterMdcUntouched() throws Exception {
        MDC.put(SpaceMdcFilter.MDC_KB, "outer-space");
        AtomicReference<String> seen = new AtomicReference<>();
        FilterChain chain = (req, res) -> seen.set(MDC.get(SpaceMdcFilter.MDC_KB));

        filter.doFilter(new MockHttpServletRequest("GET", "/api/chat"), new MockHttpServletResponse(), chain);

        assertEquals("outer-space", seen.get());
        assertEquals("outer-space", MDC.get(SpaceMdcFilter.MDC_KB));
    }
}
