package com.rag.common;

import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** P29/D9：不存在的路由/静态资源必须返回 404，不再落入 500 兜底。 */
class GlobalExceptionHandlerTest {

    @Test
    void noResourceMapsTo404WithDedicatedCode() {
        NoResourceFoundException ex = mock(NoResourceFoundException.class);
        when(ex.getResourcePath()).thenReturn("api/tenants/overview");

        var response = new GlobalExceptionHandler().handleNoResource(ex);

        assertThat(response.getStatusCode().value()).isEqualTo(404);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getCode()).isEqualTo(4040);
        assertThat(response.getBody().getMessage()).contains("资源不存在");
    }
}
