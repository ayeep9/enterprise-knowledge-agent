package com.rag.rag.retrieve.experiment;

import com.rag.rag.retrieve.experiment.model.ExperimentSpec;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RetrievalExperimentProperties 单测：默认关闭（关闭时检索行为与 P21 完全一致）+ 列表查找。
 */
class RetrievalExperimentPropertiesTest {

    @Test
    void defaultsAreOff() {
        RetrievalExperimentProperties props = new RetrievalExperimentProperties();
        assertFalse(props.isEnabled());
        assertEquals("query", props.getBucketBy());
        assertTrue(props.isMetricsEnabled());
        assertTrue(props.isAuditEnabled());
        assertTrue(props.experimentsOrEmpty().isEmpty());
        assertNull(props.find("none"));
    }

    @Test
    void findLocatesConfiguredExperiment() {
        RetrievalExperimentProperties props = new RetrievalExperimentProperties();
        ExperimentSpec spec = new ExperimentSpec();
        spec.setExpId("exp1");
        props.setExperiments(new ArrayList<>(List.of(spec)));
        assertEquals(spec, props.find("exp1"));
    }
}
