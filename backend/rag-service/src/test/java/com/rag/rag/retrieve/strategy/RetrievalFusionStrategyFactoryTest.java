package com.rag.rag.retrieve.strategy;

import com.rag.rag.config.RetrievalProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.rag.rag.retrieve.FusionStrategy;
import com.rag.rag.retrieve.HybridChunk;
import com.rag.rag.retrieve.RetrievalParams;
import com.rag.rag.retrieve.strategy.config.RetrievalFusionProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.env.MockEnvironment;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 融合策略工厂单测（P21 门禁①⑥：策略选择、灰度、异常降级、签名）。
 */
class RetrievalFusionStrategyFactoryTest {

    private static final RetrievalParams PARAMS = RetrievalParams.from(null, new RetrievalProperties());

    private static MockEnvironment env() {
        return new MockEnvironment();
    }

    private static RetrievalFusionStrategyFactory factory(MockEnvironment env,
                                                          RetrievalFusionStrategy... extra) {
        List<RetrievalFusionStrategy> list = new ArrayList<>(List.of(
                new RrfFusionStrategy(), new LinearWeightFusionStrategy(), new RawScoreFusionStrategy()));
        list.addAll(List.of(extra));
        return new RetrievalFusionStrategyFactory(list,
                new RetrievalFusionSettings(env, new RetrievalFusionProperties()), null);
    }

    private static Map<String, HybridChunk> pool() {
        Map<String, HybridChunk> pool = new LinkedHashMap<>();
        pool.put("1:0", new HybridChunk(1L, 0, "t1", "c1", 0.9d, 3.0d, 0.0d, "both"));
        pool.put("2:0", new HybridChunk(2L, 0, "t2", "c2", 0.5d, 1.0d, 0.0d, "both"));
        return pool;
    }

    private static ObjectProvider<MeterRegistry> provider(MeterRegistry registry) {
        return new ObjectProvider<>() {
            @Override
            public MeterRegistry getObject() {
                return registry;
            }

            @Override
            public MeterRegistry getObject(Object... args) {
                return registry;
            }

            @Override
            public MeterRegistry getIfAvailable() {
                return registry;
            }

            @Override
            public MeterRegistry getIfUnique() {
                return registry;
            }
        };
    }

    private static FusionStrategy baseline() {
        return new FusionStrategy() {
            @Override
            public String name() {
                return "rrf";
            }

            @Override
            public List<HybridChunk> fuse(Map<String, HybridChunk> pool, List<String> vectorIds,
                                          List<String> bm25Ids, RetrievalParams params) {
                List<HybridChunk> out = new ArrayList<>();
                for (String id : vectorIds) {
                    HybridChunk c = pool.get(id);
                    if (c != null) {
                        out.add(c);
                    }
                }
                return out;
            }
        };
    }

    private static List<String> ids() {
        return List.of("1:0", "2:0");
    }

    @Test
    @DisplayName("内置三策略自动注册，别名可用于 supports")
    void registersBuiltInStrategiesWithAliases() {
        RetrievalFusionStrategyFactory f = factory(env());
        assertEquals(List.of("linear-weight", "raw", "rrf"), new ArrayList<>(f.available()));
        assertTrue(f.supports("weighted"), "weighted 是 linear-weight 的别名");
        assertTrue(f.supports("reciprocal-rank"), "reciprocal-rank 是 rrf 的别名");
        assertFalse(f.supports("bogus"));
    }

    @Test
    @DisplayName("同名策略保留先注册者（去重）")
    void duplicateNameKeepsFirstRegistration() {
        RetrievalFusionStrategy duplicate = new RetrievalFusionStrategy() {
            @Override
            public String name() {
                return "reciprocal-rank";
            }

            @Override
            public List<FusedChunk> fusion(List<VectorChunk> vectorChunks, List<Bm25Chunk> bm25Chunks,
                                           FusionParam param) {
                return List.of();
            }
        };
        RetrievalFusionStrategyFactory f = factory(env(), duplicate);
        assertEquals(3, f.available().size(), "别名归一后同名只保留一份");
    }

    @Test
    @DisplayName("策略名合法时按策略生效且不降级")
    void usesConfiguredStrategy() {
        MockEnvironment env = env();
        env.setProperty(RetrievalFusionSettings.KEY_NAME, "raw");
        RetrievalFusionStrategyFactory f = factory(env);
        FusionOutcome outcome = f.fuse(pool(), ids(), ids(), PARAMS, baseline());
        assertFalse(outcome.degraded());
        assertEquals("raw", outcome.strategyName());
        assertEquals(2, outcome.chunks().size());
        assertEquals("raw", f.strategyName());
    }

    @Test
    @DisplayName("未知策略名 → 告警并降级基线 RRF（不抛异常）")
    void unknownStrategyDegradesToBaseline() {
        MockEnvironment env = env();
        env.setProperty(RetrievalFusionSettings.KEY_NAME, "no-such-strategy");
        RetrievalFusionStrategyFactory f = factory(env);
        FusionOutcome outcome = f.fuse(pool(), ids(), ids(), PARAMS, baseline());
        assertTrue(outcome.degraded());
        assertTrue(outcome.strategyName().contains("降级"), "策略名应带降级标记: " + outcome.strategyName());
        assertEquals(2, outcome.chunks().size(), "降级后仍有结果，链路不中断");
        assertEquals("1:0", outcome.chunks().get(0).id());
    }

    @Test
    @DisplayName("灰度禁用策略 → 降级基线 RRF")
    void disabledStrategyDegradesToBaseline() {
        MockEnvironment env = env();
        env.setProperty(RetrievalFusionSettings.KEY_NAME, "linear-weight");
        env.setProperty(RetrievalFusionSettings.KEY_ENABLED, "rrf");
        RetrievalFusionStrategyFactory f = factory(env);
        assertEquals(List.of("rrf"), f.enabled());
        FusionOutcome outcome = f.fuse(pool(), ids(), ids(), PARAMS, baseline());
        assertTrue(outcome.degraded());
        assertTrue(outcome.strategyName().startsWith("rrf"));
    }

    @Test
    @DisplayName("策略实现抛异常 → 降级基线 RRF，不阻断检索")
    void strategyExceptionDegradesToBaseline() {
        RetrievalFusionStrategy boom = new RetrievalFusionStrategy() {
            @Override
            public String name() {
                return "boom";
            }

            @Override
            public List<FusedChunk> fusion(List<VectorChunk> vectorChunks, List<Bm25Chunk> bm25Chunks,
                                           FusionParam param) {
                throw new IllegalStateException("模拟策略异常");
            }
        };
        MockEnvironment env = env();
        env.setProperty(RetrievalFusionSettings.KEY_NAME, "boom");
        RetrievalFusionStrategyFactory f = factory(env, boom);
        FusionOutcome outcome = f.fuse(pool(), ids(), ids(), PARAMS, baseline());
        assertTrue(outcome.degraded());
        assertEquals(2, outcome.chunks().size());
    }

    @Test
    @DisplayName("策略返回池外分片 → 丢弃，不凭空造正文")
    void dropsChunksMissingFromPool() {
        RetrievalFusionStrategy ghost = new RetrievalFusionStrategy() {
            @Override
            public String name() {
                return "ghost";
            }

            @Override
            public List<FusedChunk> fusion(List<VectorChunk> vectorChunks, List<Bm25Chunk> bm25Chunks,
                                           FusionParam param) {
                return List.of(new FusedChunk(999L, 0, 1.0d, 1.0d, 1.0d, "both"));
            }
        };
        MockEnvironment env = env();
        env.setProperty(RetrievalFusionSettings.KEY_NAME, "ghost");
        RetrievalFusionStrategyFactory f = factory(env, ghost);
        FusionOutcome outcome = f.fuse(pool(), ids(), ids(), PARAMS, baseline());
        assertFalse(outcome.degraded());
        assertTrue(outcome.chunks().isEmpty());
    }

    @Test
    @DisplayName("签名随参数变化（门禁③：缓存隔离依据）")
    void signatureFollowsParameterChanges() {
        MockEnvironment env = env();
        RetrievalFusionStrategyFactory f = factory(env);
        String baseSig = f.strategySignature();
        assertEquals(f.currentParam().signature(), baseSig);

        env.setProperty(RetrievalFusionSettings.KEY_RRF_K, "10");
        String changed = f.strategySignature();
        assertNotEquals(baseSig, changed, "rrf-k 变化必须改变签名");
        assertEquals(12, changed.length(), "签名固定 12 位");

        env.setProperty(RetrievalFusionSettings.KEY_RRF_K, "60");
        assertEquals(baseSig, f.strategySignature(), "复原参数后签名回到原值（可命中旧缓存）");
    }

    @Test
    @DisplayName("策略结果按融合分降序回填正文与双路原始分")
    void fillsHybridChunksWithScores() {
        MockEnvironment env = env();
        env.setProperty(RetrievalFusionSettings.KEY_NAME, "linear-weight");
        RetrievalFusionStrategyFactory f = factory(env);
        FusionOutcome outcome = f.fuse(pool(), ids(), ids(), PARAMS, baseline());
        assertEquals("1:0", outcome.chunks().get(0).id());
        HybridChunk top = outcome.chunks().get(0);
        assertEquals("c1", top.content(), "正文来自池，策略不接触正文");
        assertEquals(0.9d, top.vectorScore(), 1e-9);
        assertEquals(3.0d, top.bm25Score(), 1e-9);
        assertTrue(top.rrfScore() > 0.0d, "融合得分写回 rrfScore 字段");
        assertTrue(Objects.equals("both", top.source()));
    }

    @Test
    @DisplayName("降级路径同样记录原始分分布（门禁④：指标不断档）")
    void degradedFusionStillRecordsScoreSamples() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        FusionMetrics metrics = new FusionMetrics(provider(registry), true);
        MockEnvironment env = env();
        env.setProperty(RetrievalFusionSettings.KEY_NAME, "no-such-strategy");
        List<RetrievalFusionStrategy> list = new ArrayList<>(List.of(
                new RrfFusionStrategy(), new LinearWeightFusionStrategy(), new RawScoreFusionStrategy()));
        RetrievalFusionStrategyFactory f = new RetrievalFusionStrategyFactory(list,
                new RetrievalFusionSettings(env, new RetrievalFusionProperties()), metrics);
        FusionOutcome outcome = f.fuse(pool(), ids(), ids(), PARAMS, baseline());
        assertTrue(outcome.degraded());
        Map<String, Object> snap = metrics.snapshot();
        assertEquals(true, snap.get("available"));
        @SuppressWarnings("unchecked")
        Map<String, Object> score = (Map<String, Object>) snap.get("scoreVector");
        assertEquals(2L, ((Number) score.get("count")).longValue(), "降级也要有原始分样本");
    }
}
