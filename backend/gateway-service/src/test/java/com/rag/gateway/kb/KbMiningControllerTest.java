package com.rag.gateway.kb;

import com.rag.common.context.UserContext;
import com.rag.kb.mining.DatasetExporter;
import com.rag.kb.mining.MiningProperties;
import com.rag.kb.mining.MiningService;
import com.rag.kb.pipeline.KbAccessDeniedException;
import com.rag.kb.entity.KbSpaceEntity;
import com.rag.kb.space.rbac.KbRbacService;
import com.rag.kb.space.rbac.KbRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** P29 门禁⑤：READER 导出/触发 1003、报表可读、导出响应头。 */
class KbMiningControllerTest {

    private MiningService service;

    private MiningProperties properties;

    private KbRbacService rbac;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        service = Mockito.mock(MiningService.class);
        properties = new MiningProperties();
        rbac = Mockito.mock(KbRbacService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new KbMiningController(service, properties, rbac)).build();
        UserContext.set("alice");
        when(rbac.resolveKbId(any(), eq("alice"))).thenReturn("kb-a");
        when(rbac.require(any(), any(), any(), Mockito.anyBoolean(), any(), any()))
                .thenReturn(Mockito.mock(KbSpaceEntity.class));
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void readerExportReturns1003() throws Exception {
        doThrow(new KbAccessDeniedException("需要管理员权限")).when(rbac)
                .require(eq("kb-a"), eq("alice"), eq(KbRole.ADMIN), eq(true), eq("mining-export"), isNull());

        mockMvc.perform(get("/api/kb/mining/export").param("kbId", "kb-a").param("format", "jsonl"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(1003));
    }

    @Test
    void reportIsReadable() throws Exception {
        when(service.report("kb-a")).thenReturn(Map.of("hardCases", 3, "hardRate", 0.3));

        mockMvc.perform(get("/api/kb/mining/report").param("kbId", "kb-a"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.hardCases").value(3));
    }

    @Test
    void exportReturnsAttachmentAndBatchHeaders() throws Exception {
        DatasetExporter.ExportResult result = new DatasetExporter.ExportResult("batch-1", "jsonl", 2,
                "{\"messages\":[]}\n", "abc", List.of(1L), LocalDateTime.now());
        when(service.export(eq("kb-a"), eq("jsonl"), eq("alice"))).thenReturn(result);

        mockMvc.perform(get("/api/kb/mining/export").param("kbId", "kb-a"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Export-Batch", "batch-1"))
                .andExpect(header().string("X-Export-Rows", "2"))
                .andExpect(header().string("Content-Disposition", containsString("attachment")));
    }

    @Test
    void statusExposesHotSwitchValues() throws Exception {
        mockMvc.perform(get("/api/kb/mining/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.reindexEnabled").value(true));
    }

    @Test
    void triggerReindexDelegates() throws Exception {
        when(service.triggerReindex("kb-a", "alice")).thenReturn(Map.of("status", "CREATED", "taskId", 9L));

        mockMvc.perform(post("/api/kb/mining/reindex/trigger")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"kbId\":\"kb-a\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CREATED"));
    }
}