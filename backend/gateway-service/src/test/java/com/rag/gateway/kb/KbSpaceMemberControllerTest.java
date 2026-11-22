package com.rag.gateway.kb;

import com.rag.common.context.UserContext;
import com.rag.kb.config.KbSpaceProperties;
import com.rag.kb.entity.KbSpaceMemberEntity;
import com.rag.kb.space.KbQuotaService;
import com.rag.kb.space.KbSpaceService;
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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 空间/成员/配额 API 单测：开关 503、创建、状态快照、成员与配额委托（P19 门禁①–⑤）。
 */
class KbSpaceMemberControllerTest {

    private KbSpaceService spaceService;
    private KbRbacService rbac;
    private KbQuotaService quotaService;
    private KbSpaceProperties properties;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        spaceService = Mockito.mock(KbSpaceService.class);
        rbac = Mockito.mock(KbRbacService.class);
        quotaService = Mockito.mock(KbQuotaService.class);
        properties = new KbSpaceProperties();
        mockMvc = MockMvcBuilders.standaloneSetup(
                new KbSpaceMemberController(spaceService, rbac, quotaService, properties)).build();
        UserContext.set("alice");
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void returnsServiceUnavailableWhenModuleDisabled() throws Exception {
        properties.setEnabled(false);
        mockMvc.perform(get("/api/kb/spaces"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(9999))
                .andExpect(jsonPath("$.message").value("空间模块已关闭（ai.kb.space.enabled=false）"));
        mockMvc.perform(post("/api/kb/spaces/kb-a/members")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"userId\":\"bob\",\"role\":\"READER\"}"))
                .andExpect(status().isServiceUnavailable());
        verify(spaceService, never()).list(anyString());
        verify(rbac, never()).addMember(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void createsSpaceForCurrentUser() throws Exception {
        when(spaceService.create(eq("团队空间"), eq("说明"), eq("alice"), isNull()))
                .thenReturn(Map.of("kbId", "kb-alice-abc123", "name", "团队空间", "role", "OWNER"));
        mockMvc.perform(post("/api/kb/spaces")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"团队空间\",\"description\":\"说明\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.kbId").value("kb-alice-abc123"))
                .andExpect(jsonPath("$.data.role").value("OWNER"));
    }

    @Test
    void listsSpacesForCurrentUser() throws Exception {
        when(spaceService.list("alice")).thenReturn(List.of(Map.of("kbId", "kb-a")));
        mockMvc.perform(get("/api/kb/spaces"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].kbId").value("kb-a"));
    }

    @Test
    void statusSnapshotExposesSwitchesAndDefaults() throws Exception {
        mockMvc.perform(get("/api/kb/spaces/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.rbacEnabled").value(true))
                .andExpect(jsonPath("$.data.quotaEnabled").value(true))
                .andExpect(jsonPath("$.data.defaultMaxDocuments").value(1000))
                .andExpect(jsonPath("$.data.defaultMaxStorageBytes").value(1073741824));
    }

    @Test
    void listsMembersAfterReaderCheck() throws Exception {
        KbSpaceMemberEntity member = new KbSpaceMemberEntity();
        member.setKbId("kb-a");
        member.setUserId("bob");
        member.setRole("EDITOR");
        member.setGrantedBy("alice");
        member.setCreatedAt(LocalDateTime.now());
        when(rbac.members("kb-a")).thenReturn(List.of(member));
        mockMvc.perform(get("/api/kb/spaces/kb-a/members"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].userId").value("bob"))
                .andExpect(jsonPath("$.data[0].role").value("EDITOR"));
        verify(rbac).require(eq("kb-a"), eq("alice"), eq(KbRole.READER), eq(false), eq("查看成员"), isNull());
    }

    @Test
    void addsMemberDelegatingToRbac() throws Exception {
        KbSpaceMemberEntity saved = new KbSpaceMemberEntity();
        saved.setKbId("kb-a");
        saved.setUserId("bob");
        saved.setRole("READER");
        when(rbac.addMember("kb-a", "bob", "READER", "alice", null)).thenReturn(saved);
        mockMvc.perform(post("/api/kb/spaces/kb-a/members")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"userId\":\"bob\",\"role\":\"READER\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.userId").value("bob"));
    }

    @Test
    void removesMember() throws Exception {
        mockMvc.perform(delete("/api/kb/spaces/kb-a/members/bob"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.removed").value(true));
        verify(rbac).removeMember("kb-a", "bob", "alice", null);
    }

    @Test
    void quotaReadRequiresReaderAndReturnsView() throws Exception {
        when(quotaService.view("kb-a")).thenReturn(Map.of("maxDocuments", 10, "documents", 3L));
        mockMvc.perform(get("/api/kb/spaces/kb-a/quota"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.maxDocuments").value(10));
        verify(rbac).require(eq("kb-a"), eq("alice"), eq(KbRole.READER), eq(false), eq("查看配额"), isNull());
    }

    @Test
    void quotaUpdateRequiresAdminAndParsesNumbers() throws Exception {
        when(quotaService.view("kb-a")).thenReturn(Map.of("maxDocuments", 5));
        mockMvc.perform(put("/api/kb/spaces/kb-a/quota")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"maxDocuments\":5,\"maxChunks\":\"50\",\"maxStorageBytes\":\"1024\"}"))
                .andExpect(status().isOk());
        verify(rbac).require(eq("kb-a"), eq("alice"), eq(KbRole.ADMIN), eq(true), eq("修改配额"), isNull());
        verify(quotaService).update("kb-a", 5, 50, 1024L, "alice", null);
    }

    @Test
    void disableEnableAndDeleteDelegateToService() throws Exception {
        when(spaceService.disable("kb-a", "alice", null)).thenReturn(Map.of("status", "DISABLED"));
        when(spaceService.enable("kb-a", "alice", null)).thenReturn(Map.of("status", "ACTIVE"));
        when(spaceService.delete("kb-a", "alice", null)).thenReturn(Map.of("status", "DELETED"));
        mockMvc.perform(post("/api/kb/spaces/kb-a/disable"))
                .andExpect(jsonPath("$.data.status").value("DISABLED"));
        mockMvc.perform(post("/api/kb/spaces/kb-a/enable"))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"));
        mockMvc.perform(delete("/api/kb/spaces/kb-a"))
                .andExpect(jsonPath("$.data.status").value("DELETED"));
    }
}
