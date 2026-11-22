package com.rag.gateway.stream;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.bridge.langchain4j.stream.StreamRouteProperties;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P16 门禁①④：旧流式路由开关（放行/503 降级）与热切换（同一实例改配置即生效）。
 */
class StreamLegacyRouteFilterTest {

    private MockHttpServletRequest request(String path) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
        request.setServletPath(path);
        return request;
    }

    @Test
    void enabledPassesThroughToLegacyController() throws Exception {
        StreamRouteProperties properties = new StreamRouteProperties();
        StreamLegacyRouteFilter filter = new StreamLegacyRouteFilter(properties, new ObjectMapper());
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request(StreamLegacyRouteFilter.LEGACY_PATH), new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(filter.rejectedCount()).isZero();
    }

    @Test
    void disabledReturns503WithFallbackMessage() throws Exception {
        StreamRouteProperties properties = new StreamRouteProperties();
        properties.getLegacyRoute().setEnabled(false);
        properties.getLegacyRoute().setFallbackMessage("请改用新接口");
        StreamLegacyRouteFilter filter = new StreamLegacyRouteFilter(properties, new ObjectMapper());
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request(StreamLegacyRouteFilter.LEGACY_PATH), response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getContentType()).contains("application/json");
        assertThat(response.getContentAsString()).contains("\"code\":6501")
                .contains("请改用新接口")
                .contains("/internal/agent/stream/chat");
        assertThat(filter.rejectedCount()).isEqualTo(1);
    }

    @Test
    void otherPathsAreNotFiltered() throws Exception {
        StreamRouteProperties properties = new StreamRouteProperties();
        properties.getLegacyRoute().setEnabled(false);
        StreamLegacyRouteFilter filter = new StreamLegacyRouteFilter(properties, new ObjectMapper());
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request("/api/chat"), new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(filter.rejectedCount()).isZero();
    }

    @Test
    void toggleTakesEffectWithoutRestart() throws Exception {
        StreamRouteProperties properties = new StreamRouteProperties();
        StreamLegacyRouteFilter filter = new StreamLegacyRouteFilter(properties, new ObjectMapper());
        MockFilterChain first = new MockFilterChain();
        filter.doFilter(request(StreamLegacyRouteFilter.LEGACY_PATH), new MockHttpServletResponse(), first);
        assertThat(first.getRequest()).isNotNull();

        properties.getLegacyRoute().setEnabled(false);
        MockHttpServletResponse rejectedResponse = new MockHttpServletResponse();
        MockFilterChain second = new MockFilterChain();
        filter.doFilter(request(StreamLegacyRouteFilter.LEGACY_PATH), rejectedResponse, second);
        assertThat(second.getRequest()).isNull();
        assertThat(rejectedResponse.getStatus()).isEqualTo(503);
    }
}
