package com.rag.rag.retrieve.experiment;

import com.rag.rag.retrieve.experiment.model.ExperimentSpec;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ExperimentValidator 单测（P22 门禁④）：同 kbId 互斥、重复 expId、占比越界、variants 必填。
 */
class ExperimentValidatorTest {

    private static ExperimentGroup variant(String version) {
        ExperimentGroup g = new ExperimentGroup();
        g.setVersion(version);
        return g;
    }

    private static ExperimentSpec spec(String expId, int percent, String... kbIds) {
        ExperimentSpec s = new ExperimentSpec();
        s.setExpId(expId);
        s.setTrafficPercent(percent);
        s.setKbIds(new ArrayList<>(List.of(kbIds)));
        s.setVariants(new ArrayList<>(List.of(variant("v-" + expId))));
        return s;
    }

    @Test
    void sameKbInTwoExperimentsRejectsTheLaterOne() {
        ExperimentValidator validator = new ExperimentValidator(5);
        ExperimentSpec exp1 = spec("exp1", 30, "kb-alice");
        ExperimentSpec exp2 = spec("exp2", 50, "kb-alice", "kb-carol");
        ExperimentValidator.Result result = validator.validate(List.of(exp1, exp2));

        assertEquals(1, result.accepted().size());
        assertSame(exp1, result.accepted().get(0));
        assertEquals(1, result.rejected().size());
        assertEquals("exp2", result.rejected().get(0).expId());
        assertTrue(result.rejected().get(0).reason().contains("冲突"), result.rejected().get(0).reason());
    }

    @Test
    void duplicateExpIdRejected() {
        ExperimentValidator validator = new ExperimentValidator(5);
        ExperimentValidator.Result result = validator.validate(List.of(
                spec("exp1", 10, "kb-a"), spec("exp1", 20, "kb-b")));
        assertEquals(1, result.accepted().size());
        assertEquals(1, result.rejected().size());
        assertTrue(result.rejected().get(0).reason().contains("重复"));
    }

    @Test
    void outOfRangePercentRejected() {
        ExperimentValidator validator = new ExperimentValidator(5);
        ExperimentValidator.Result result = validator.validate(List.of(spec("exp1", 101, "kb-a")));
        assertTrue(result.accepted().isEmpty());
        assertEquals(1, result.rejected().size());
        assertTrue(result.rejected().get(0).reason().contains("越界"));
    }

    @Test
    void enabledWithoutVariantsRejected() {
        ExperimentValidator validator = new ExperimentValidator(5);
        ExperimentSpec s = spec("exp1", 10, "kb-a");
        s.setVariants(new ArrayList<>());
        ExperimentValidator.Result result = validator.validate(List.of(s));
        assertTrue(result.accepted().isEmpty());
        assertTrue(result.rejected().get(0).reason().contains("variants"));
    }

    @Test
    void resultCachedByFingerprint() {
        ExperimentValidator validator = new ExperimentValidator(5);
        List<ExperimentSpec> specs = List.of(spec("exp1", 10, "kb-a"));
        ExperimentValidator.Result first = validator.validate(specs);
        ExperimentValidator.Result second = validator.validate(specs);
        assertSame(first, second, "相同配置应命中指纹缓存");
        assertNotNull(first.fingerprint());

        specs.get(0).setTrafficPercent(20);
        ExperimentValidator.Result third = validator.validate(specs);
        assertNotNull(third);
        assertEquals(20, third.accepted().get(0).effectivePercent());
    }
}
