package com.rag.gateway.slo;

import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** P31 门禁①：Nacos 热刷新必须整体覆盖，撤回的租户覆盖项不能残留。 */
class SloConfigRefresherTest {

    @Test
    void refreshAppliesNewValuesAndDropsRemovedKeys() {
        SloProperties props = new SloProperties();
        SloThreadPoolManager pools = mock(SloThreadPoolManager.class);

        MockEnvironment env = new MockEnvironment();
        env.setProperty("rag.slo.tenants.t1.p95-ms", "100");
        env.setProperty("rag.slo.defaults.p95-ms", "2500");
        SloConfigRefresher refresher = new SloConfigRefresher(env, props, pools);
        refresher.onApplicationEvent(new EnvironmentChangeEvent(Set.of("rag.slo.tenants.t1.p95-ms")));

        assertThat(props.getDefaults().getP95Ms()).isEqualTo(2500L);
        assertThat(props.getTenants()).containsKey("t1");
        assertThat(props.getTenants().get("t1").getP95Ms()).isEqualTo(100L);
        verify(pools).refresh();

        // 模拟 Nacos 中删除租户覆盖：新环境里不再包含 tenants.t1
        MockEnvironment cleared = new MockEnvironment();
        cleared.setProperty("rag.slo.defaults.p95-ms", "2500");
        SloConfigRefresher second = new SloConfigRefresher(cleared, props, pools);
        second.onApplicationEvent(new EnvironmentChangeEvent(Set.of("rag.slo.tenants")));

        assertThat(props.getTenants()).isEmpty();
        assertThat(props.getDefaults().getP95Ms()).isEqualTo(2500L);
    }

    @Test
    void ignoresUnrelatedKeys() {
        SloProperties props = new SloProperties();
        SloThreadPoolManager pools = mock(SloThreadPoolManager.class);
        SloConfigRefresher refresher = new SloConfigRefresher(new MockEnvironment(), props, pools);
        props.setSlowThresholdMs(1234);

        refresher.onApplicationEvent(new EnvironmentChangeEvent(Set.of("rag.tenant.enabled")));

        assertThat(props.getSlowThresholdMs()).isEqualTo(1234);
    }
}