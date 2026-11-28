package com.rag.agent.metrics;

import com.rag.common.entity.DocEntity;
import com.rag.common.repository.DocumentRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;

/**
 * P31 / D新-2：工具空间解析单测。
 */
class ToolSpaceResolverTest {

    private DocumentRepository documents;
    private ToolSpaceResolver resolver;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        documents = Mockito.mock(DocumentRepository.class);
        ObjectProvider<DocumentRepository> provider = Mockito.mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(documents);
        resolver = new ToolSpaceResolver(provider);
        MDC.clear();
    }

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    @Test
    void explicitSpaceArgWinsOverEverything() {
        MDC.put("kbId", "kb-mdc");
        assertEquals("kb-explicit", resolver.resolve(Map.of("spaceId", "kb-explicit", "kbId", "kb-other")));
    }

    @Test
    void requestMdcUsedWhenArgsHaveNoSpace() {
        MDC.put("kbId", "kb-mdc");
        assertEquals("kb-mdc", resolver.resolve(Map.of("docId", 12L)));
    }

    @Test
    void docIdResolvesToDocumentKb() {
        DocEntity doc = new DocEntity();
        doc.setKbId("kb-alice");
        when(documents.findById(12L)).thenReturn(Optional.of(doc));

        assertEquals("kb-alice", resolver.resolve(Map.of("docId", 12L)));
    }

    @Test
    void visibleDocsUseSingleCommonKb() {
        DocEntity a = new DocEntity();
        a.setKbId("kb-alice");
        DocEntity b = new DocEntity();
        b.setKbId("kb-alice");
        when(documents.findById(1L)).thenReturn(Optional.of(a));
        when(documents.findById(2L)).thenReturn(Optional.of(b));

        assertEquals("kb-alice", resolver.resolve(Map.of("__visibleDocIds", List.of(1L, 2L))));
    }

    @Test
    void visibleDocsAcrossSpacesFallBackToUnknown() {
        DocEntity a = new DocEntity();
        a.setKbId("kb-alice");
        DocEntity b = new DocEntity();
        b.setKbId("kb-bob");
        when(documents.findById(1L)).thenReturn(Optional.of(a));
        when(documents.findById(2L)).thenReturn(Optional.of(b));

        assertEquals(ToolSpaceResolver.UNKNOWN, resolver.resolve(Map.of("__visibleDocIds", List.of(1L, 2L))));
    }

    @Test
    void repositoryFailureDegradesToUnknown() {
        when(documents.findById(12L)).thenThrow(new RuntimeException("db down"));

        assertEquals(ToolSpaceResolver.UNKNOWN, resolver.resolve(Map.of("docId", 12L)));
    }

    @Test
    void noContextAtAllIsUnknown() {
        assertEquals(ToolSpaceResolver.UNKNOWN, resolver.resolve(Map.of()));
        assertEquals(ToolSpaceResolver.UNKNOWN, resolver.resolve(null));
    }
}
