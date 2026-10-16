package com.rag.agent.service.retrieve;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RrfFusion 单元测试：标准 RRF 公式（k=60）确定性验证。
 */
class RrfFusionTest {

    @Test
    void bothLists_oneDocRanksHigher() {
        // A 同时出现在两路 rank0；B 只在路1 rank1（注意 B 是第二个，rank=1）
        Map<String, Double> score = RrfFusion.fuse(
                List.of(List.of("A", "B"), List.of("A", "C")), 60);
        // A = 1/61 + 1/61
        assertEquals(2.0 / 61.0, score.get("A"), 1e-9);
        // B 仅路1 rank1 = 1/(60+2)
        assertEquals(1.0 / 62.0, score.get("B"), 1e-9);
        assertTrue(score.get("A") > score.get("B"), "两路命中的 A 应高于单路命中的 B");
    }

    @Test
    void laterRankLosesScore() {
        // rank0: 1/61 ≈ 0.01639；rank1: 1/62 ≈ 0.01613
        Map<String, Double> score = RrfFusion.fuse(List.of(List.of("x", "y")), 60);
        assertTrue(score.get("x") > score.get("y"));
    }

    @Test
    void customK_affectsDenominator() {
        Map<String, Double> score = RrfFusion.fuse(List.of(List.of("z")), 10);
        assertEquals(1.0 / (10 + 1), score.get("z"), 1e-9);
    }

    @Test
    void emptyInput_returnsEmpty() {
        assertTrue(RrfFusion.fuse(List.of(), 60).isEmpty());
        assertTrue(RrfFusion.fuse(null, 60).isEmpty());
    }
}
