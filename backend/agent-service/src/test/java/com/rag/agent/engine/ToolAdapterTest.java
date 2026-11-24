package com.rag.agent.engine;

import com.rag.common.config.AgentProperties;
import com.rag.rag.tool.Tool;
import com.rag.rag.tool.ToolRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.tool.ToolCallback;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P26 门禁③：工具双向适配器单测（一套工具定义，两套引擎通用）。
 */
class ToolAdapterTest {

    private Tool knowledgeTool;
    private ToolAdapter adapter;

    @BeforeEach
    void setUp() throws Exception {
        knowledgeTool = mock(Tool.class);
        when(knowledgeTool.name()).thenReturn("knowledge_retrieval");
        when(knowledgeTool.description()).thenReturn("检索知识库切片");
        doReturn(Map.of("query", Map.of("type", "string", "required", true)))
                .when(knowledgeTool).parameters();
        when(knowledgeTool.isHighRisk()).thenReturn(false);
        when(knowledgeTool.execute(any()))
                .thenAnswer(inv -> "chunk:" + ((Map<?, ?>) inv.getArgument(0)).get("query"));

        Tool riskTool = mock(Tool.class);
        when(riskTool.name()).thenReturn("delete_doc");
        when(riskTool.isHighRisk()).thenReturn(true);

        adapter = new ToolAdapter(new ToolRegistry(List.of(knowledgeTool, riskTool)), new AgentProperties());
    }

    @Test
    void callbacks_skipHighRiskAndCarryJsonSchema() {
        List<ToolCallback> callbacks = adapter.toSpringAiCallbacks("alice", Set.of(7L));
        assertEquals(1, callbacks.size(), "高危工具不得暴露给模型");
        ToolCallback cb = callbacks.get(0);
        assertEquals("knowledge_retrieval", cb.getToolDefinition().name());
        assertTrue(cb.getToolDefinition().description().contains("检索"));
        String schema = cb.getToolDefinition().inputSchema();
        assertTrue(schema.contains("\"type\":\"object\""), schema);
        assertTrue(schema.contains("\"required\":[\"query\"]"), schema);
    }

    @Test
    void callback_injectsUserContextAndParsesJsonArgs() throws Exception {
        ToolCallback cb = adapter.toSpringAiCallbacks("alice", Set.of(7L)).get(0);
        String out = cb.call("{\"query\":\"报销流程\"}");
        assertEquals("chunk:报销流程", out);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(knowledgeTool).execute(captor.capture());
        Map<String, Object> args = captor.getValue();
        assertEquals("报销流程", args.get("query"));
        assertEquals("alice", args.get("__userId"), "鉴权上下文必须透传给存量工具");
        assertEquals(List.of(7L), args.get("__visibleDocIds"));
    }

    @Test
    void callback_truncatesLongOutputByAgentProperties() throws Exception {
        AgentProperties props = new AgentProperties();
        props.setToolOutputMaxChars(20);
        doReturn("x".repeat(50)).when(knowledgeTool).execute(any());
        ToolAdapter small = new ToolAdapter(new ToolRegistry(List.of(knowledgeTool)), props);

        String out = small.toSpringAiCallbacks("alice", Set.of()).get(0).call("{}");
        assertEquals("x".repeat(20) + "…(truncated)", out);
    }

    @Test
    void callback_rejectsMalformedJson() {
        ToolCallback cb = adapter.toSpringAiCallbacks("alice", Set.of()).get(0);
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> cb.call("not-json"));
        assertTrue(ex.getMessage().contains("knowledge_retrieval"), ex.getMessage());
    }

    @Test
    void callback_wrapsToolExecutionFailure() throws Exception {
        doThrow(new RuntimeException("db down")).when(knowledgeTool).execute(any());
        ToolCallback cb = adapter.toSpringAiCallbacks("alice", Set.of()).get(0);
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> cb.call("{}"));
        assertTrue(ex.getMessage().contains("db down"), ex.getMessage());
    }

    @Test
    void reverseAdapter_wrapsCallbackAsRagTool() throws Exception {
        ToolCallback cb = adapter.toSpringAiCallbacks("alice", Set.of()).get(0);
        Tool back = adapter.toRagTool(cb);
        assertEquals("knowledge_retrieval", back.name());
        assertTrue(back.parameters().containsKey("query"));
        assertEquals("chunk:报销", back.execute(Map.of("query", "报销")));
    }
}
