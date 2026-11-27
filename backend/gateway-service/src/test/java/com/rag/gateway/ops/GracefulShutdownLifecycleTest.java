package com.rag.gateway.ops;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** P29/D4：SmartLifecycle 必须在 Tomcat graceful shutdown 之前执行 drain。 */
class GracefulShutdownLifecycleTest {

    private final DeployProperties props = new DeployProperties();
    private final GracefulShutdownManager manager = mock(GracefulShutdownManager.class);

    @Test
    void phaseIsHigherThanWebServerGracefulShutdown() {
        GracefulShutdownLifecycle lifecycle = new GracefulShutdownLifecycle(props, manager);
        // Spring Boot 4.1.1 WebServerGracefulShutdownLifecycle.getPhase() = Integer.MAX_VALUE - 1024
        assertThat(lifecycle.getPhase()).isGreaterThan(Integer.MAX_VALUE - 1024);
    }

    @Test
    void stopRunsDrainBeforeCallback() {
        GracefulShutdownLifecycle lifecycle = new GracefulShutdownLifecycle(props, manager);
        AtomicBoolean called = new AtomicBoolean(false);

        lifecycle.stop(() -> called.set(true));

        verify(manager).doShutdown("smart-lifecycle", false);
        assertThat(called).isTrue();
        assertThat(lifecycle.isRunning()).isFalse();
    }

    @Test
    void disabledSwitchFallsBackToDefaultShutdown() {
        props.getGracefulShutdown().setEnabled(false);
        GracefulShutdownLifecycle lifecycle = new GracefulShutdownLifecycle(props, manager);

        lifecycle.stop(() -> { });

        verify(manager, never()).doShutdown(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyBoolean());
    }

    @Test
    void alreadyTerminatedSkipsDuplicateDrain() {
        when(manager.isTerminated()).thenReturn(true);
        GracefulShutdownLifecycle lifecycle = new GracefulShutdownLifecycle(props, manager);

        lifecycle.stop(() -> { });

        verify(manager, never()).doShutdown(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyBoolean());
    }
}
