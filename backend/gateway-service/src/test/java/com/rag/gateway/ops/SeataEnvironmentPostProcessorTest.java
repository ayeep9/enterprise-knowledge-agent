package com.rag.gateway.ops;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.mock.env.MockEnvironment;

import java.net.ServerSocket;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P29/D1：Seata 开关与 TC 连通性前置校验。
 */
class SeataEnvironmentPostProcessorTest {

    private final SeataEnvironmentPostProcessor processor = new SeataEnvironmentPostProcessor();

    @Test
    void disabledDoesNothingEvenWithoutGrouplist() {
        MockEnvironment env = new MockEnvironment();
        assertDoesNotThrow(() -> processor.postProcessEnvironment(env, new SpringApplication()));
    }

    @Test
    void enabledWithoutGrouplistFailsFast() {
        MockEnvironment env = new MockEnvironment().withProperty("seata.enabled", "true");
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> processor.postProcessEnvironment(env, new SpringApplication()));
        assertTrue(ex.getMessage().contains("SEATA_GROUPLIST"));
    }

    @Test
    void enabledWithUnreachableTcFailsFast() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("SEATA_ENABLED", "true")
                .withProperty("SEATA_GROUPLIST", "127.0.0.1:1");
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> processor.postProcessEnvironment(env, new SpringApplication()));
        assertTrue(ex.getMessage().contains("不可达"));
    }

    @Test
    void enabledWithReachableTcPasses() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            MockEnvironment env = new MockEnvironment()
                    .withProperty("seata.enabled", "true")
                    .withProperty("seata.service.grouplist.default", "127.0.0.1:" + server.getLocalPort());
            assertDoesNotThrow(() -> processor.postProcessEnvironment(env, new SpringApplication()));
        }
    }
}
