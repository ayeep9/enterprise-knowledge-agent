package com.rag.gateway.kb;

import com.rag.common.ApiResponse;
import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.context.UserContext;
import com.rag.kb.space.rbac.KbRbacService;
import com.rag.rag.retrieve.experiment.ExperimentAuditSink;
import com.rag.rag.retrieve.experiment.ExperimentGroup;
import com.rag.rag.retrieve.experiment.ExperimentMetrics;
import com.rag.rag.retrieve.experiment.ExperimentOverrides;
import com.rag.rag.retrieve.experiment.ExperimentRoute;
import com.rag.rag.retrieve.experiment.ExperimentValidator;
import com.rag.rag.retrieve.experiment.RetrievalExperimentProperties;
import com.rag.rag.retrieve.experiment.RetrievalExperimentRouter;
import com.rag.rag.retrieve.experiment.model.ExperimentSpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * KbExperimentController 单测（P22 门禁⑥）：READER 写接口 403、在线切量、一键关闭、冲突拒绝项展示、开关 503。
 */
class KbExperimentControllerTest {

    private RetrievalExperimentProperties props;

    private ExperimentOverrides overrides;

    private KbRbacService rbac;

    private RetrievalExperimentRouter router;

    private final List<String> audits = new ArrayList<>();

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(value);
        return p;
    }

    private static ExperimentGroup variant() {
        ExperimentGroup g = new ExperimentGroup();
        g.setVersion("variant-A");
        g.setFusionStrategy("linear-weight");
        return g;
    }

    private static ExperimentSpec spec(String expId, int percent, String... kbIds) {
        ExperimentSpec s = new ExperimentSpec();
        s.setExpId(expId);
        s.setEnabled(true);
        s.setKbIds(new ArrayList<>(List.of(kbIds)));
        s.setTrafficPercent(percent);
        s.setVariants(new ArrayList<>(List.of(variant())));
        return s;
    }

    private KbExperimentController controller(boolean enabled) {
        props.setEnabled(enabled);
        ExperimentValidator validator = new ExperimentValidator(5);
        ExperimentMetrics metrics = new ExperimentMetrics(null, false);
        ExperimentAuditSink sink = (event, expId, oldPercent, newPercent, detail) -> audits.add(event);
        return new KbExperimentController(provider(router), provider(props), provider(overrides),
                provider(validator), provider(sink), provider(metrics), rbac);
    }

    @BeforeEach
    void setUp() {
        props = new RetrievalExperimentProperties();
        props.setExperiments(new ArrayList<>(List.of(spec("exp1", 30, "kb-alice"))));
        overrides = new ExperimentOverrides();
        rbac = mock(KbRbacService.class);
        router = mock(RetrievalExperimentRouter.class);
        UserContext.set("alice");
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void listExposesAcceptedExperimentsAndConflictRejections() {
        props.setExperiments(new ArrayList<>(List.of(
                spec("exp1", 30, "kb-alice"), spec("exp2", 50, "kb-alice"))));
        ApiResponse<Map<String, Object>> resp = controller(true).list();
        assertEquals(0, resp.getCode());
        Map<String, Object> data = resp.getData();
        assertEquals(true, data.get("configured"));
        assertEquals(1, ((List<?>) data.get("experiments")).size());
        List<?> rejected = (List<?>) data.get("rejected");
        assertEquals(1, rejected.size());
        assertEquals("exp2", ((Map<?, ?>) rejected.get(0)).get("expId"));
    }

    @Test
    void currentPreviewsRoute() {
        ExperimentRoute route = new ExperimentRoute("exp1", "variant-A", false, variant(), "sig000000001");
        when(router.preview("kb-alice", "q")).thenReturn(route);
        ApiResponse<Map<String, Object>> resp = controller(true).current("kb-alice", "q");
        Map<String, Object> data = resp.getData();
        assertEquals(false, data.get("baseline"));
        assertEquals("sig000000001", data.get("experimentSignature"));
        @SuppressWarnings("unchecked")
        Map<String, Object> view = (Map<String, Object>) data.get("route");
        assertEquals("variant-A", view.get("version"));
    }

    @Test
    void readerCannotUpdateOrStop() {
        when(rbac.isPlatformAdmin("alice")).thenReturn(false);
        BizException ex = assertThrows(BizException.class,
                () -> controller(true).update("exp1", 50, true));
        assertEquals(ErrorCode.FORBIDDEN, ex.getErrorCode());
        assertThrows(BizException.class, () -> controller(true).stop("exp1"));
        assertThrows(BizException.class, () -> controller(true).stopAll());
        assertTrue(overrides.percentOf("exp1") == null, "未授权不得写覆盖");
    }

    @Test
    void adminUpdateWritesOverrideAndAudits() {
        when(rbac.isPlatformAdmin("alice")).thenReturn(true);
        ResponseEntity<ApiResponse<Map<String, Object>>> resp = controller(true).update("exp1", 80, true);
        assertEquals(200, resp.getStatusCode().value());
        assertEquals(80, overrides.percentOf("exp1"));
        assertEquals(Boolean.TRUE, overrides.enabledOf("exp1"));
        assertTrue(audits.contains("EXPERIMENT_UPDATED"), "审计必须落库事件");
    }

    @Test
    void updateRejectsUnknownExperimentAndIllegalPercent() {
        when(rbac.isPlatformAdmin("alice")).thenReturn(true);
        assertThrows(BizException.class, () -> controller(true).update("no-such", 10, null));
        assertThrows(BizException.class, () -> controller(true).update("exp1", 101, null));
    }

    @Test
    void stopAllBypassesFrameworkAndResetRestores() {
        when(rbac.isPlatformAdmin("alice")).thenReturn(true);
        ResponseEntity<ApiResponse<Map<String, Object>>> resp = controller(true).stopAll();
        assertEquals(200, resp.getStatusCode().value());
        assertTrue(overrides.isStoppedAll());
        assertTrue(audits.contains("EXPERIMENT_STOPPED_ALL"));

        controller(true).resetOverrides();
        assertFalse(overrides.isStoppedAll());
        assertTrue(audits.contains("EXPERIMENT_OVERRIDES_RESET"));
    }

    @Test
    void writeEndpointsReturn503WhenFrameworkDisabled() {
        when(rbac.isPlatformAdmin("alice")).thenReturn(true);
        ResponseEntity<ApiResponse<Map<String, Object>>> resp = controller(false).update("exp1", 10, true);
        assertEquals(503, resp.getStatusCode().value());
        assertEquals(9999, resp.getBody().getCode());
    }
}
