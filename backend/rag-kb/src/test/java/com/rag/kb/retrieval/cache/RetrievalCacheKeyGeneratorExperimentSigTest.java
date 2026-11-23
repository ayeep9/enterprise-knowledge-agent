package com.rag.kb.retrieval.cache;

import com.rag.kb.config.RetrievalCacheProperties;
import com.rag.rag.retrieve.RetrievalParams;
import com.rag.rag.retrieve.experiment.ExperimentSignatureProvider;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * RetrievalCacheKeyGenerator 实验签名单测（P22 门禁③）：
 * 基线（框架关闭/实验内基线）保持 P21 的 8 段 key 不变，只有实验版本才追加第 9 段 experimentSig。
 */
class RetrievalCacheKeyGeneratorExperimentSigTest {

    private static RetrievalParams params() {
        return new RetrievalParams(true, 20, 20, "rrf", 60, 0.5d, 0.5d,
                false, "bge-m3", 5, 20, 3, 30, true, "bge-m3");
    }

    private static Set<Long> visible() {
        return new LinkedHashSet<>(List.of(1L));
    }

    @Test
    void baselineKeepsEightSegments() {
        RetrievalCacheProperties properties = new RetrievalCacheProperties();
        RetrievalCacheKeyGenerator generator = new RetrievalCacheKeyGenerator(properties);
        String key = generator.generate("kb-alice", "请假流程", visible(), params());
        assertEquals(8, key.split(":").length, "基线 key 必须与 P21 完全一致（8 段）");
        assertNull(generator.experimentSignature());
    }

    @Test
    void experimentAppendsNinthSegmentOnlyWhenSignaturePresent() {
        RetrievalCacheProperties properties = new RetrievalCacheProperties();
        ExperimentSignatureProvider provider = () -> "exp123456789";
        RetrievalCacheKeyGenerator generator = new RetrievalCacheKeyGenerator(properties, null, provider);

        String key = generator.generate("kb-alice", "请假流程", visible(), params());
        assertEquals(9, key.split(":").length, "实验版本 key 追加 experimentSig 段");
        assertEquals("exp123456789", generator.experimentSignature());

        ExperimentSignatureProvider blank = () -> "  ";
        RetrievalCacheKeyGenerator noSig = new RetrievalCacheKeyGenerator(properties, null, blank);
        assertEquals(8, noSig.generate("kb-alice", "请假流程", visible(), params()).split(":").length,
                "空白签名视为基线");
    }

    @Test
    void differentExperimentSignatureIsolatesCache() {
        RetrievalCacheProperties properties = new RetrievalCacheProperties();
        RetrievalCacheKeyGenerator baseline = new RetrievalCacheKeyGenerator(properties);
        RetrievalCacheKeyGenerator variantA = new RetrievalCacheKeyGenerator(properties, null, () -> "sigA");
        RetrievalCacheKeyGenerator variantB = new RetrievalCacheKeyGenerator(properties, null, () -> "sigB");

        String kBase = baseline.generate("kb-alice", "q", visible(), params());
        String kA = variantA.generate("kb-alice", "q", visible(), params());
        String kB = variantB.generate("kb-alice", "q", visible(), params());

        assertNotEquals(kBase, kA, "基线与实验组不得互相命中");
        assertNotEquals(kA, kB, "不同实验版本不得互相命中");
        // 同组同问句仍然稳定命中
        assertEquals(kA, variantA.generate("kb-alice", "q", visible(), params()));
    }
}
