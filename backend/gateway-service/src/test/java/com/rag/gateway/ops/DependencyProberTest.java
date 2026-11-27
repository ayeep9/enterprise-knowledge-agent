package com.rag.gateway.ops;

import org.junit.jupiter.api.Test;
import org.springframework.core.env.Environment;

import java.net.ServerSocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** P29/D3：自检必须读取 Spring 注入的 RabbitMQ 地址，而不是写死回环/集群端口。 */
class DependencyProberTest {

    private final Environment environment = mock(Environment.class);
    private final DeployProperties props = new DeployProperties();

    private DependencyProber prober() {
        return new DependencyProber(null, null, null, null, null, null, props, environment);
    }

    @Test
    void rabbitProbeReadsSpringInjectedHostAndPort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            when(environment.getProperty("spring.rabbitmq.host")).thenReturn("127.0.0.1");
            when(environment.getProperty("spring.rabbitmq.port")).thenReturn(String.valueOf(socket.getLocalPort()));

            assertThat(prober().probeRabbit())
                    .contains("127.0.0.1:" + socket.getLocalPort() + " connected");
        }
    }

    @Test
    void rabbitProbeFallsBackToDeployProperties() {
        props.getDependency().setRabbitHost("127.0.0.1");
        props.getDependency().setRabbitPort(1);

        assertThatThrownBy(() -> prober().probeRabbit())
                .hasMessageContaining("127.0.0.1:1");
    }
}
