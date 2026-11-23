package com.rag.rag.retrieve.strategy;

import com.rag.rag.retrieve.strategy.config.RetrievalFusionProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cloud.context.environment.EnvironmentChangeEvent;
import org.springframework.cloud.context.scope.refresh.RefreshScopeRefreshedEvent;
import org.springframework.mock.env.MockEnvironment;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 配置变更监听单测（P21 交付物 10：审计埋点 —— 策略切换 / 参数变更）。
 */
class RetrievalFusionChangeListenerTest {

    /** 记录审计事件的桩。 */
    private static final class RecordingSink implements FusionAuditSink {

        private final List<String[]> events = new ArrayList<>();

        @Override
        public void onFusionConfigChanged(String event, String oldSignature, String newSignature,
                                          FusionParam newParam) {
            events.add(new String[]{event, oldSignature, newSignature, newParam.name()});
        }
    }

    private static ObjectProvider<FusionAuditSink> provider(FusionAuditSink sink) {
        return new ObjectProvider<>() {
            @Override
            public FusionAuditSink getObject(Object... args) {
                return sink;
            }

            @Override
            public FusionAuditSink getIfAvailable() {
                return sink;
            }

            @Override
            public FusionAuditSink getIfUnique() {
                return sink;
            }

            @Override
            public FusionAuditSink getObject() {
                return sink;
            }
        };
    }

    @Test
    @DisplayName("策略名变化 → 审计 STRATEGY_CHANGED，签名同步更新")
    void strategyChangeEmitsStrategyChanged() {
        MockEnvironment env = new MockEnvironment();
        RetrievalFusionSettings settings = new RetrievalFusionSettings(env, new RetrievalFusionProperties());
        RecordingSink sink = new RecordingSink();
        RetrievalFusionChangeListener listener = new RetrievalFusionChangeListener(settings, provider(sink));
        String before = listener.lastSignature();

        env.setProperty(RetrievalFusionSettings.KEY_NAME, "linear-weight");
        listener.onEnvironmentChange(new EnvironmentChangeEvent(
                Set.of(RetrievalFusionSettings.KEY_NAME)));

        assertEquals(1, sink.events.size());
        assertEquals("STRATEGY_CHANGED", sink.events.get(0)[0]);
        assertEquals(before, sink.events.get(0)[1]);
        assertEquals("linear-weight", sink.events.get(0)[3]);
        assertEquals("linear-weight", listener.lastStrategy());
        assertTrue(!before.equals(listener.lastSignature()));
    }

    @Test
    @DisplayName("仅参数变化 → 审计 PARAMS_CHANGED（策略名不变）")
    void paramsChangeEmitsParamsChanged() {
        MockEnvironment env = new MockEnvironment();
        RetrievalFusionSettings settings = new RetrievalFusionSettings(env, new RetrievalFusionProperties());
        RecordingSink sink = new RecordingSink();
        RetrievalFusionChangeListener listener = new RetrievalFusionChangeListener(settings, provider(sink));

        env.setProperty(RetrievalFusionSettings.KEY_RRF_K, "10");
        listener.onRefreshScopeRefreshed(new RefreshScopeRefreshedEvent());

        assertEquals(1, sink.events.size());
        assertEquals("PARAMS_CHANGED", sink.events.get(0)[0]);
        assertEquals("rrf", sink.events.get(0)[3]);
    }

    @Test
    @DisplayName("签名未变（无关键/重复事件）→ 不写审计")
    void unchangedSignatureEmitsNothing() {
        MockEnvironment env = new MockEnvironment();
        RetrievalFusionSettings settings = new RetrievalFusionSettings(env, new RetrievalFusionProperties());
        RecordingSink sink = new RecordingSink();
        RetrievalFusionChangeListener listener = new RetrievalFusionChangeListener(settings, provider(sink));

        listener.onEnvironmentChange(new EnvironmentChangeEvent(Set.of("rag.retrieval.vector-top-k")));
        listener.onRefreshScopeRefreshed(new RefreshScopeRefreshedEvent());

        assertTrue(sink.events.isEmpty());
        assertEquals("rrf", listener.lastStrategy());
    }
}
