package com.rag.gateway.kb;

import com.rag.common.GlobalExceptionHandler;
import com.rag.common.context.UserContext;
import com.rag.kb.diagnose.AlarmTicketService;
import com.rag.kb.diagnose.DiagnosisEngine;
import com.rag.kb.diagnose.config.DiagnoseProperties;
import com.rag.kb.pipeline.KbAccessDeniedException;
import com.rag.kb.space.rbac.KbRbacService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 诊断/告警管理接口单测（P25 门禁④：越权 1003、READER 只读、开关 503）。 */
class KbDiagnoseControllerTest {

    private AlarmTicketService ticketService;
    private DiagnosisEngine engine;
    private DiagnoseProperties properties;
    private KbRbacService rbac;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        ticketService = Mockito.mock(AlarmTicketService.class);
        engine = Mockito.mock(DiagnosisEngine.class);
        properties = new DiagnoseProperties();
        properties.setEnabled(true);
        rbac = Mockito.mock(KbRbacService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new KbDiagnoseController(ticketService, engine, properties, rbac))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        UserContext.set("alice");
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void statusReturnsRunState() throws Exception {
        when(ticketService.status("alice")).thenReturn(Map.of(
                "enabled", true, "windowMinutes", 5, "openTickets", 2L,
                "push", Map.of("enabled", false)));
        mockMvc.perform(get("/api/kb/diagnose/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.openTickets").value(2));
    }

    @Test
    void ticketsPassesFiltersToService() throws Exception {
        when(ticketService.list(eq("alice"), eq("kb-a"), eq("OPEN"), eq("LOW_RECALL"), eq(0), eq(20)))
                .thenReturn(Map.of("total", 1L, "items", List.of(Map.of("ticketId", 9L)), "spaceId", "kb-a"));
        mockMvc.perform(get("/api/kb/diagnose/tickets")
                        .param("spaceId", "kb-a").param("status", "OPEN")
                        .param("rootCause", "LOW_RECALL").param("page", "0").param("size", "20"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.total").value(1));
    }

    @Test
    void detailReturnsTicketView() throws Exception {
        when(ticketService.detail("alice", 9L)).thenReturn(Map.of("ticketId", 9L, "status", "OPEN"));
        mockMvc.perform(get("/api/kb/diagnose/tickets/9"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ticketId").value(9));
    }

    @Test
    void readerAccessDeniedIsMappedTo1003() throws Exception {
        when(ticketService.detail("alice", 9L))
                .thenThrow(new KbAccessDeniedException("角色权限不足：需要 READER，当前 NONE"));
        mockMvc.perform(get("/api/kb/diagnose/tickets/9"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(1003));
    }

    @Test
    void nonAdminCannotTriggerRun() throws Exception {
        when(rbac.isPlatformAdmin("alice")).thenReturn(false);
        mockMvc.perform(post("/api/kb/diagnose/run"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(1003));
        verify(engine, never()).runOnce(any());
    }

    @Test
    void adminRunReturns503WhenDiagnoseDisabled() throws Exception {
        when(rbac.isPlatformAdmin("alice")).thenReturn(true);
        properties.setEnabled(false);
        mockMvc.perform(post("/api/kb/diagnose/run"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(2023));
        verify(engine, never()).runOnce(any());
    }

    @Test
    void adminRunDelegatesToEngine() throws Exception {
        when(rbac.isPlatformAdmin("alice")).thenReturn(true);
        when(engine.runOnce("kb-a")).thenReturn(Map.of("enabled", true, "created", 1));
        mockMvc.perform(post("/api/kb/diagnose/run").param("kbId", "kb-a"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.created").value(1));
    }

    @Test
    void exportStreamsCsvAttachment() throws Exception {
        when(ticketService.export("alice", "kb-a", null)).thenReturn("ticketId,spaceId\n1,kb-a\n".getBytes("UTF-8"));
        mockMvc.perform(get("/api/kb/diagnose/tickets/export").param("spaceId", "kb-a"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition",
                        org.hamcrest.Matchers.containsString("alarm-tickets-")))
                .andExpect(header().string("Content-Type",
                        org.hamcrest.Matchers.containsString("text/csv")));
    }

    @Test
    void rootCausesReturnsDictionary() throws Exception {
        LinkedHashSet<String> causes = new LinkedHashSet<>(List.of("LOW_RECALL", "UNKNOWN"));
        when(ticketService.rootCauses()).thenReturn(causes);
        mockMvc.perform(get("/api/kb/diagnose/root-causes"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rootCauses").isArray());
    }

    @Test
    void silenceDelegatesMinutes() throws Exception {
        when(ticketService.silence("alice", 9L, 30)).thenReturn(Map.of("ticketId", 9L, "status", "SILENCED"));
        mockMvc.perform(post("/api/kb/diagnose/tickets/9/silence")
                        .contentType("application/json").content("{\"minutes\":30}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SILENCED"));
        verify(ticketService).silence(eq("alice"), anyLong(), anyInt());
    }
}
