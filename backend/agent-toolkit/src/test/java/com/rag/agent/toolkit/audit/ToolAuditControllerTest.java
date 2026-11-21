package com.rag.agent.toolkit.audit;

import com.rag.agent.toolkit.config.ToolProperties;
import com.rag.agent.toolkit.ratelimit.RateLimitRouter;
import com.rag.common.context.UserContext;
import com.rag.common.entity.UserEntity;
import com.rag.common.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * ToolAuditController 单测（P12 门禁④⑤）：查询开关 503、普通用户强制本人、
 * 管理员全量、时间格式 400、状态接口聚合审计与限流模式。
 */
@ExtendWith(MockitoExtension.class)
@SuppressWarnings("unchecked")
class ToolAuditControllerTest {

    @Mock
    private ToolAuditService service;

    @Mock
    private ObjectProvider<UserRepository> users;

    @Mock
    private ObjectProvider<RateLimitRouter> routerProvider;

    @Mock
    private UserRepository userRepository;

    private ToolProperties properties;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        properties = new ToolProperties();
        ToolAuditController controller = new ToolAuditController(service, properties, users, routerProvider);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    private static Map<String, Object> pageData() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("total", 1L);
        data.put("page", 0);
        data.put("size", 20);
        data.put("pages", 1);
        data.put("items", java.util.List.of());
        return data;
    }

    @Test
    void queryDisabledReturns503BeforeTouchingService() throws Exception {
        properties.getAudit().setQueryEnabled(false);
        UserContext.set("alice");

        mockMvc.perform(get("/internal/tool-audit/list"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(503));
    }

    @Test
    void memberIsForcedToOwnScopeEvenIfUserIdPassed() throws Exception {
        UserContext.set("alice");
        when(service.search(any(), any(), anyBoolean())).thenReturn(pageData());
        UserEntity member = new UserEntity();
        member.setUserId("alice");
        member.setRole("MEMBER");
        when(users.getIfAvailable()).thenReturn(userRepository);
        when(userRepository.findById("alice")).thenReturn(Optional.of(member));

        mockMvc.perform(get("/internal/tool-audit/list").param("userId", "bob"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.meta.scope").value("SELF"))
                .andExpect(jsonPath("$.data.meta.admin").value(false))
                .andExpect(jsonPath("$.data.meta.currentUser").value("alice"));

        verify(service).search(argThat(q -> q != null && "bob".equals(q.getUserId())), eq("alice"), eq(false));
    }

    @Test
    void adminGetsAllScope() throws Exception {
        UserContext.set("alice");
        when(service.search(any(), any(), anyBoolean())).thenReturn(pageData());
        UserEntity admin = new UserEntity();
        admin.setUserId("alice");
        admin.setRole("ADMIN");
        when(users.getIfAvailable()).thenReturn(userRepository);
        when(userRepository.findById("alice")).thenReturn(Optional.of(admin));

        mockMvc.perform(get("/internal/tool-audit/list").param("userId", "bob"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.meta.scope").value("ALL"))
                .andExpect(jsonPath("$.data.meta.admin").value(true));

        verify(service).search(any(), eq("alice"), eq(true));
    }

    @Test
    void invalidTimeIsBadRequest() throws Exception {
        UserContext.set("alice");
        when(users.getIfAvailable()).thenReturn(null);
        when(service.search(any(), any(), anyBoolean()))
                .thenThrow(new IllegalArgumentException("时间格式非法（支持 yyyy-MM-dd）: 2026/01/01"));

        mockMvc.perform(get("/internal/tool-audit/list").param("from", "2026/01/01"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400));
    }

    @Test
    void missingRepositoryIsServiceUnavailable() throws Exception {
        UserContext.set("alice");
        when(users.getIfAvailable()).thenReturn(null);
        when(service.search(any(), any(), anyBoolean()))
                .thenThrow(new IllegalStateException("审计仓库未装配（无数据库连接）"));

        mockMvc.perform(get("/internal/tool-audit/list"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(503));
    }

    @Test
    void statusAggregatesAuditAndRateLimitMode() throws Exception {
        when(service.status()).thenReturn(Map.of("enabled", true, "table", "agent_tool_audit"));
        RateLimitRouter router = org.mockito.Mockito.mock(RateLimitRouter.class);
        when(router.status()).thenReturn(Map.of("mode", "redis"));
        when(routerProvider.getIfAvailable()).thenReturn(router);

        mockMvc.perform(get("/internal/tool-audit/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.audit.table").value("agent_tool_audit"))
                .andExpect(jsonPath("$.data.rateLimit.mode").value("redis"));
    }

    @Test
    void statusWithoutRouterReportsFallbackMode() throws Exception {
        when(service.status()).thenReturn(Map.of("enabled", false));
        when(routerProvider.getIfAvailable()).thenReturn(null);

        mockMvc.perform(get("/internal/tool-audit/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rateLimit.mode").value("memory(no-router)"));
    }
}
