package com.rag.rag.retrieve.experiment;

import com.rag.common.repository.DocumentRepository;
import com.rag.rag.retrieve.RetrievalParams;
import com.rag.rag.retrieve.experiment.model.ExperimentSpec;
import com.rag.rag.retrieve.strategy.FusionParam;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * RetrievalExperimentRouter 单测（P22 门禁①②③④⑤）：按空间染色、占比抽样、白名单、
 * 多空间/空集/框架关闭/一键关闭回基线、在线覆盖、签名稳定与上下文覆盖。
 */
class RetrievalExperimentRouterTest {

    private static final String KB = "kb-alice";

    private ExperimentOverrides overrides;

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(value);
        when(p.getObject()).thenReturn(value);
        return p;
    }

    private static ExperimentGroup variant() {
        ExperimentGroup g = new ExperimentGroup();
        g.setVersion("variant-A");
        g.setFusionStrategy("linear-weight");
        g.setVectorWeight(0.9d);
        g.setBm25Weight(0.1d);
        g.setRrfK(30);
        g.setVectorTopK(7);
        g.setRerankEnabled(false);
        return g;
    }

    private static ExperimentSpec spec(int percent) {
        ExperimentSpec s = new ExperimentSpec();
        s.setExpId("exp1");
        s.setName("检索A/B");
        s.setEnabled(true);
        s.setKbIds(new ArrayList<>(List.of(KB)));
        s.setTrafficPercent(percent);
        s.setVariants(new ArrayList<>(List.of(variant())));
        return s;
    }

    private RetrievalExperimentRouter router(boolean enabled, int percent, List<String> kbIds,
                                             DocumentRepository repo) {
        if (repo == null) {
            repo = mock(DocumentRepository.class);
            when(repo.findDistinctKbIdsByDocIdIn(any())).thenReturn(kbIds);
        }
        RetrievalExperimentProperties props = new RetrievalExperimentProperties();
        props.setEnabled(enabled);
        props.setExperiments(new ArrayList<>(List.of(spec(percent))));
        return new RetrievalExperimentRouter(provider(props), provider(repo), overrides,
                new ExperimentValidator(5), new ExperimentMetrics(null, false));
    }

    private static Set<Long> visible() {
        return Set.of(1L);
    }

    @Test
    void thirtyPercentTrafficIsStableAndSplit() {
        overrides = new ExperimentOverrides();
        RetrievalExperimentRouter router = router(true, 30, List.of(KB), null);
        int variantHits = 0;
        int total = 800;
        for (int i = 0; i < total; i++) {
            ExperimentRoute route = router.resolve("请假流程问题-" + i, visible());
            assertNotNull(route);
            if (!route.baseline()) {
                variantHits++;
                assertEquals("exp1", route.expId());
                assertEquals("variant-A", route.version());
            } else {
                assertEquals("exp1", route.expId());
                assertNull(route.experimentSignature(), "实验内基线不应追加缓存签名");
            }
        }
        double ratio = variantHits * 1.0d / total;
        assertTrue(ratio > 0.2d && ratio < 0.4d, "30% 分流实测=" + ratio);
    }

    @Test
    void sameQueryRoutesToSameBucket() {
        overrides = new ExperimentOverrides();
        RetrievalExperimentRouter router = router(true, 50, List.of(KB), null);
        ExperimentRoute first = router.resolve("同一问句", visible());
        for (int i = 0; i < 20; i++) {
            ExperimentRoute again = router.resolve("同一问句", visible());
            assertEquals(first.baseline(), again.baseline(), "同一问句必须稳定同组");
            assertEquals(first.version(), again.version());
        }
    }

    @Test
    void kbOutsideWhitelistAlwaysBaseline() {
        overrides = new ExperimentOverrides();
        RetrievalExperimentRouter router = router(true, 100, List.of("kb-other"), null);
        for (int i = 0; i < 30; i++) {
            ExperimentRoute route = router.resolve("q" + i, visible());
            assertTrue(route.baseline());
        }
    }

    @Test
    void multiSpaceOrEmptyVisibleSetFallsBackToBaseline() {
        overrides = new ExperimentOverrides();
        RetrievalExperimentRouter multi = router(true, 100, List.of(KB, "kb-bob"), null);
        assertTrue(multi.resolve("q", visible()).baseline(), "跨空间不做实验路由");

        RetrievalExperimentRouter empty = router(true, 100, List.of(), null);
        assertTrue(empty.resolve("q", Set.of()).baseline());
    }

    @Test
    void frameworkDisabledAndStopAllFallBackToBaseline() {
        overrides = new ExperimentOverrides();
        RetrievalExperimentRouter disabled = router(false, 100, List.of(KB), null);
        assertTrue(disabled.resolve("q", visible()).baseline());
        assertNull(disabled.experimentSignature());

        RetrievalExperimentRouter router = router(true, 100, List.of(KB), null);
        assertFalse(router.resolve("q", visible()).baseline());
        overrides.stopAll();
        assertTrue(router.resolve("q", visible()).baseline(), "一键关闭全部实验立即旁路");
    }

    @Test
    void overridesChangePercentAndEnabledAtRuntime() {
        overrides = new ExperimentOverrides();
        RetrievalExperimentRouter router = router(true, 0, List.of(KB), null);
        assertTrue(router.resolve("q", visible()).baseline(), "占比 0 不进入实验");

        overrides.update("exp1", 100, true);
        for (int i = 0; i < 10; i++) {
            assertFalse(router.resolve("q" + i, visible()).baseline(), "在线切量 100% 立即生效");
        }
        overrides.update("exp1", null, false);
        assertTrue(router.resolve("q", visible()).baseline(), "在线停用立即生效");
    }

    @Test
    void repositoryFailureFallsBackToBaseline() {
        overrides = new ExperimentOverrides();
        DocumentRepository broken = mock(DocumentRepository.class);
        when(broken.findDistinctKbIdsByDocIdIn(any())).thenThrow(new RuntimeException("db down"));
        RetrievalExperimentRouter router = router(true, 100, List.of(KB), broken);
        assertTrue(router.resolve("q", visible()).baseline(), "路由异常不得阻断检索");
    }

    @Test
    void signatureIsTwelveCharsStableAndExposedThroughContext() {
        overrides = new ExperimentOverrides();
        RetrievalExperimentRouter router = router(true, 100, List.of(KB), null);
        ExperimentRoute route = router.resolve("签名问句", visible());
        assertFalse(route.baseline());
        assertEquals(12, route.signature().length());
        assertEquals(route.signature(), router.resolve("签名问句", visible()).signature());

        try {
            ExperimentContext.set(route);
            assertEquals(route.signature(), router.experimentSignature());
        } finally {
            ExperimentContext.clear();
        }
        assertNull(router.experimentSignature(), "基线不得追加 experimentSig（保持 P21 8 段 key）");
    }

    @Test
    void contextAppliesGroupOverridesToRetrievalAndFusionParams() {
        ExperimentGroup g = variant();
        ExperimentRoute route = new ExperimentRoute("exp1", "variant-A", false, g, "abc123456789");
        RetrievalParams base = new RetrievalParams(true, 20, 20, "rrf", 60, 0.5d, 0.5d,
                true, "bge-m3", 5, 20, 3, 30, true, "bge-m3");
        FusionParam fusion = new FusionParam("rrf", 60, 0.5d, 0.5d, false, List.of("rrf", "linear-weight"));

        try {
            ExperimentContext.set(route);
            RetrievalParams params = ExperimentContext.applyToParams(base);
            assertEquals(7, params.vectorTopK());
            assertEquals(30, params.rrfK());
            assertFalse(params.rerankEnabled());
            // P8 的 RetrievalParams 只认 rrf/weighted，linear-weight 走 P21 FusionParam 通道
            assertEquals("rrf", params.fusionStrategy());

            FusionParam fused = ExperimentContext.applyToFusion(fusion);
            assertEquals("linear-weight", fused.name());
            assertEquals(0.9d, fused.vectorWeight());
            assertEquals(0.1d, fused.bm25Weight());
            assertEquals(30, fused.rrfK());
        } finally {
            ExperimentContext.clear();
        }
        assertEquals(base, ExperimentContext.applyToParams(base), "上下文清空后必须完全回基线");
    }
}
