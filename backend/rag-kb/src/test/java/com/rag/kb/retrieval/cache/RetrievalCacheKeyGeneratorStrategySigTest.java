package com.rag.kb.retrieval.cache;

import com.rag.kb.config.RetrievalCacheProperties;
import com.rag.rag.retrieve.RetrievalParams;
import com.rag.rag.retrieve.strategy.FusionSignatureProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 缓存 key 策略签名段单测（P21 门禁③：策略/权重变化自动隔离缓存）。
 */
class RetrievalCacheKeyGeneratorStrategySigTest {

    private static RetrievalParams params() {
        return new RetrievalParams(true, 20, 20, "rrf", 60, 0.5, 0.5,
                false, "bge-m3", 5, 20, 3, 30, true, "bge-m3");
    }

    private static Set<Long> visible(Long... ids) {
        return new LinkedHashSet<>(List.of(ids));
    }

    /** 可变的签名桩：模拟 Nacos 改参数。 */
    private static final class MutableProvider implements FusionSignatureProvider {

        private String signature = "aaaa11112222";

        private String name = "rrf";

        @Override
        public String strategySignature() {
            return signature;
        }

        @Override
        public String strategyName() {
            return name;
        }
    }

    @Test
    @DisplayName("无签名提供者 → key 含固定 base 段（保证 P20 行为不变）")
    void baseSegmentWhenNoProvider() {
        RetrievalCacheKeyGenerator generator = new RetrievalCacheKeyGenerator(new RetrievalCacheProperties());
        assertEquals("base", generator.strategySignature());
        String key = generator.generate("kb-a", "请假的流程是什么？", visible(1L), params());
        assertTrue(key.contains(":base:"), "key 应包含 strategySig 段: " + key);
        assertEquals(8, key.split(":").length,
                "kb:retrieval:v1:scope:paramSig:strategySig:query:visible 共 8 段: " + key);
    }

    @Test
    @DisplayName("策略签名变化 → key 变化（缓存 miss，回源）")
    void signatureChangeChangesKey() {
        MutableProvider provider = new MutableProvider();
        RetrievalCacheKeyGenerator generator =
                new RetrievalCacheKeyGenerator(new RetrievalCacheProperties(), provider);

        String first = generator.generate("kb-a", "q", visible(1L), params());
        assertTrue(first.contains(":aaaa11112222:"), "key 应包含策略签名: " + first);

        provider.signature = "bbbb33334444";
        provider.name = "linear-weight";
        String second = generator.generate("kb-a", "q", visible(1L), params());
        assertNotEquals(first, second, "切策略后 key 必须不同");

        provider.signature = "aaaa11112222";
        provider.name = "rrf";
        assertEquals(first, generator.generate("kb-a", "q", visible(1L), params()),
                "切回原策略可命中原缓存");
    }

    @Test
    @DisplayName("签名提供者返回空/抛异常 → 回退 base，key 不崩")
    void blankOrThrowingProviderFallsBackToBase() {
        FusionSignatureProvider blank = new FusionSignatureProvider() {
            @Override
            public String strategySignature() {
                return "  ";
            }

            @Override
            public String strategyName() {
                return "rrf";
            }
        };
        assertEquals("base", new RetrievalCacheKeyGenerator(
                new RetrievalCacheProperties(), blank).strategySignature());

        FusionSignatureProvider throwing = new FusionSignatureProvider() {
            @Override
            public String strategySignature() {
                throw new IllegalStateException("签名异常");
            }

            @Override
            public String strategyName() {
                return "rrf";
            }
        };
        assertEquals("base", new RetrievalCacheKeyGenerator(
                new RetrievalCacheProperties(), throwing).strategySignature());
    }
}
