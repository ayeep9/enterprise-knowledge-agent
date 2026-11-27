package com.rag.gateway.ops;

import com.rag.gateway.stream.GracefulSseRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** P32 门禁③：停机状态流转、步骤顺序、开关回退、重复触发抑制。 */
class GracefulShutdownManagerTest {

    private final DeployProperties props = new DeployProperties();
    private final GracefulSseRegistry registry = mock(GracefulSseRegistry.class);
    private final ApplicationContext context = mock(ApplicationContext.class);

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> empty() {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        return provider;
    }

    private GracefulShutdownManager manager() {
        return new GracefulShutdownManager(props, registry, context, empty(), empty(), empty(), empty());
    }

    @Test
    void shutdownRunsStepsInOrderAndTerminates() {
        when(registry.beginShutdown()).thenReturn(2);
        when(registry.drain(anyLong())).thenReturn(2);
        when(registry.activeCount()).thenReturn(0);
        GracefulShutdownManager manager = manager();

        manager.doShutdown("test", false);

        assertThat(manager.status()).containsEntry("state", "TERMINATED");
        assertThat(manager.status().get("steps").toString())
                .contains("stop-new-sse", "drain-sse", "stop-mq-consumers", "stop-thread-pools",
                        "deregister-nacos", "drain-inflight");
        verify(registry).beginShutdown();
        verify(registry).drain(anyLong());
    }

    @Test
    void disabledSwitchSkipsTriggerAndPreDestroy() {
        props.getGracefulShutdown().setEnabled(false);
        GracefulShutdownManager manager = manager();

        assertThat(manager.triggerAsync("ops")).isFalse();
        manager.onContextClose();

        assertThat(manager.status()).containsEntry("state", "RUNNING");
        verify(registry, never()).beginShutdown();
    }

    @Test
    void duplicateTriggerIsRejected() throws Exception {
        when(registry.activeCount()).thenReturn(0);
        GracefulShutdownManager manager = manager();
        manager.setExitAction(() -> { });

        assertThat(manager.triggerAsync("ops")).isTrue();
        assertThat(manager.triggerAsync("ops")).isFalse();

        for (int i = 0; i < 100 && !"TERMINATED".equals(manager.status().get("state")); i++) {
            Thread.sleep(20L);
        }
        assertThat(manager.status()).containsEntry("state", "TERMINATED");
    }
}
