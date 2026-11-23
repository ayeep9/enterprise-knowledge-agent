package com.rag.rag.retrieve.experiment;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ExperimentGroup 单测（P22 交付物 3）：版本签名稳定性与覆盖字段隔离。
 */
class ExperimentGroupTest {

    private static ExperimentGroup group() {
        ExperimentGroup g = new ExperimentGroup();
        g.setVersion("variant-A");
        g.setFusionStrategy("linear-weight");
        g.setRrfK(30);
        g.setVectorWeight(0.9d);
        g.setBm25Weight(0.1d);
        g.setVectorTopK(20);
        g.setRerankEnabled(false);
        return g;
    }

    @Test
    void signatureIsStableTwelveChars() {
        ExperimentGroup a = group();
        ExperimentGroup b = group();
        assertEquals(a.signature(), b.signature());
        assertEquals(12, a.signature().length());
        assertEquals("variant-A", a.effectiveVersion());
    }

    @Test
    void signatureChangesWhenAnyOverrideChanges() {
        ExperimentGroup base = group();
        ExperimentGroup weight = group();
        weight.setVectorWeight(0.7d);
        assertNotEquals(base.signature(), weight.signature());

        ExperimentGroup strategy = group();
        strategy.setFusionStrategy("rrf");
        assertNotEquals(base.signature(), strategy.signature());

        ExperimentGroup topK = group();
        topK.setVectorTopK(50);
        assertNotEquals(base.signature(), topK.signature());
    }

    @Test
    void emptyGroupKeepsBaselineSemantics() {
        ExperimentGroup empty = new ExperimentGroup();
        assertTrue(empty.isEmpty());
        assertFalse(group().isEmpty());
        // 空版本也必须有不含 null 的可读名
        assertEquals("unknown", empty.effectiveVersion());
    }
}
