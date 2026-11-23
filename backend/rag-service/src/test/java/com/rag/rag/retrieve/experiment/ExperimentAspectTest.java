package com.rag.rag.retrieve.experiment;

import org.aspectj.lang.ProceedingJoinPoint;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.Ordered;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ExperimentAspect 单测（P22 门禁①）：检索期间染色 + 结束后必须清理 ThreadLocal（防串组/泄漏）。
 */
class ExperimentAspectTest {

    @AfterEach
    void tearDown() {
        ExperimentContext.clear();
    }

    private static ExperimentRoute route() {
        ExperimentGroup g = new ExperimentGroup();
        g.setVersion("variant-A");
        return new ExperimentRoute("exp1", "variant-A", false, g, "sig000000001");
    }

    @Test
    void setsContextDuringProceedAndClearsAfter() throws Throwable {
        RetrievalExperimentRouter router = mock(RetrievalExperimentRouter.class);
        when(router.resolve(any(), any())).thenReturn(route());
        ExperimentAspect aspect = new ExperimentAspect(router);
        assertEquals(Ordered.HIGHEST_PRECEDENCE + 10, aspect.getOrder(), "必须比缓存切面更外层");

        ProceedingJoinPoint pjp = mock(ProceedingJoinPoint.class);
        AtomicReference<ExperimentRoute> seen = new AtomicReference<>();
        when(pjp.proceed()).thenAnswer(invocation -> {
            seen.set(ExperimentContext.current());
            return List.of("chunk");
        });

        Object out = aspect.around(pjp, "q", Set.of(1L));
        assertEquals(route(), seen.get(), "业务线程内必须能看到染色结果");
        assertNull(ExperimentContext.current(), "结束后必须清理 ThreadLocal");
        assertEquals(List.of("chunk"), out);
    }

    @Test
    void clearsContextEvenWhenRetrievalThrows() throws Throwable {
        RetrievalExperimentRouter router = mock(RetrievalExperimentRouter.class);
        when(router.resolve(any(), any())).thenReturn(route());
        ExperimentAspect aspect = new ExperimentAspect(router);

        ProceedingJoinPoint pjp = mock(ProceedingJoinPoint.class);
        when(pjp.proceed()).thenThrow(new IllegalStateException("boom"));

        assertThrows(IllegalStateException.class, () -> aspect.around(pjp, "q", Set.of(1L)));
        assertNull(ExperimentContext.current());
    }
}
