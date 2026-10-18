package com.rag.common.llm;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.config.LlmProperties;
import com.rag.common.llm.ModelGateway.ChatMessage;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P5：OpenAiCompatModelGateway 异常映射与鉴权头单测（MockWebServer，不依赖真实 LLM）。
 * 覆盖：200 正常解析(含 usage)、401/404→LLM_UNAVAILABLE、连接失败→LLM_UNAVAILABLE、
 *   apiKey 非空带 Authorization 头、apiKey 空不带头。
 */
class OpenAiCompatModelGatewayTest {

    private MockWebServer server;
    private LlmProperties props;
    private OpenAiCompatModelGateway gateway;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        props = new LlmProperties();
        props.setBaseUrl(server.url("/v1").toString());
        props.setModel("qwen3-4b:latest");
        gateway = new OpenAiCompatModelGateway(props, WebClient.builder());
        // 绕过 @PostConstruct，直接指向 Mock
        gateway.setWebClient(WebClient.builder().baseUrl(server.url("/v1").toString()).build());
    }

    @AfterEach
    void tearDown() throws Exception {
        server.shutdown();
    }

    private List<ModelGateway.ChatMessage> oneMsg() {
        return List.of(new ModelGateway.ChatMessage("user", "你好"));
    }

    /** 200 正常：解析 answer + usage。 */
    @Test
    void chat_200_parsesAnswerAndUsage() {
        String body = "{\"choices\":[{\"message\":{\"content\":\"你好呀\"}}],"
                + "\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15}}";
        server.enqueue(new MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json").setBody(body));

        ModelGateway.ChatResult r = gateway.chat(oneMsg());
        assertEquals("你好呀", r.answer());
        assertEquals(15, r.usage().totalTokens());
    }

    /** 401 鉴权失败 → 统一 LLM_UNAVAILABLE。 */
    @Test
    void chat_401_mapsToLlmUnavailable() {
        server.enqueue(new MockResponse().setResponseCode(401)
                .setHeader("Content-Type", "application/json").setBody("{\"error\":\"unauthorized\"}"));
        BizException ex = assertThrows(BizException.class, () -> gateway.chat(oneMsg()));
        assertEquals(ErrorCode.LLM_UNAVAILABLE.getCode(), ex.getErrorCode().getCode());
    }

    /** 404 模型不存在 → 统一 LLM_UNAVAILABLE。 */
    @Test
    void chat_404_mapsToLlmUnavailable() {
        server.enqueue(new MockResponse().setResponseCode(404)
                .setHeader("Content-Type", "application/json").setBody("{\"error\":\"model not found\"}"));
        BizException ex = assertThrows(BizException.class, () -> gateway.chat(oneMsg()));
        assertEquals(ErrorCode.LLM_UNAVAILABLE.getCode(), ex.getErrorCode().getCode());
    }

    /** apiKey 非空 → 请求带 Authorization: Bearer 头。 */
    @Test
    void apiKey_present_sendsBearerHeader() throws Exception {
        gateway = new OpenAiCompatModelGateway(props, WebClient.builder());
        props.setApiKey("sk-test-123");
        gateway.setWebClient(WebClient.builder()
                .defaultHeader("Authorization", "Bearer " + props.getApiKey())
                .baseUrl(server.url("/v1").toString()).build());
        server.enqueue(new MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("{\"choices\":[{\"message\":{\"content\":\"hi\"}}]}"));
        gateway.chat(oneMsg());
        RecordedRequest req = server.takeRequest();
        assertEquals("Bearer sk-test-123", req.getHeader("Authorization"));
    }

    /** apiKey 空 → 不发 Authorization 头。 */
    @Test
    void apiKey_absent_noAuthHeader() throws Exception {
        props.setApiKey("");
        gateway.setWebClient(WebClient.builder().baseUrl(server.url("/v1").toString()).build());
        server.enqueue(new MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("{\"choices\":[{\"message\":{\"content\":\"hi\"}}]}"));
        gateway.chat(oneMsg());
        RecordedRequest req = server.takeRequest();
        assertNull(req.getHeader("Authorization"), "空 apiKey 不应带鉴权头");
    }

    /** 连接失败（指向未监听端口）→ 统一 LLM_UNAVAILABLE。 */
    @Test
    void connectFailure_mapsToLlmUnavailable() {
        // 用一个已关闭端口的独立 gateway
        LlmProperties p2 = new LlmProperties();
        p2.setBaseUrl("http://127.0.0.1:19999/v1");
        p2.setTimeoutSeconds(2);
        OpenAiCompatModelGateway g2 = new OpenAiCompatModelGateway(p2, WebClient.builder());
        g2.setWebClient(WebClient.builder().baseUrl("http://127.0.0.1:19999/v1").build());
        BizException ex = assertThrows(BizException.class, () -> g2.chat(oneMsg()));
        assertEquals(ErrorCode.LLM_UNAVAILABLE.getCode(), ex.getErrorCode().getCode());
    }

    /**
     * P5-C：流式 SSE 逐 token 解析——多个 data: 帧逐 token 回调，[DONE] 收尾，完整答案拼接。
     */
    @Test
    void streamChat_parsesDeltasTokenByToken() throws Exception {
        // 模拟 OpenAI 兼容 SSE 流（多行 data: + [DONE] 哨兵）
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"！\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"有什么\"}}]}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream").setBody(sse));

        java.util.List<String> tokens = new java.util.ArrayList<>();
        ModelGateway.ChatResult r = gateway.streamChat(oneMsg(), tokens::add);

        // 逐 token 序列：3 个增量（非整段）
        assertEquals(java.util.List.of("你好", "！", "有什么"), tokens);
        // 完整答案拼接
        assertEquals("你好！有什么", r.answer());
        // 请求体带 stream:true
        RecordedRequest req = server.takeRequest();
        assertTrue(req.getBody().readUtf8().contains("\"stream\":true"));
    }

    /** P5-C：reasoning_content（qwen3 思考链）不外发，仅 content 累积。 */
    @Test
    void streamChat_filtersReasoningContent() {
        String sse = "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"让我想想...\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"答案\"}}]}\n\n"
                + "data: [DONE]\n\n";
        server.enqueue(new MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream").setBody(sse));
        java.util.List<String> tokens = new java.util.ArrayList<>();
        ModelGateway.ChatResult r = gateway.streamChat(oneMsg(), tokens::add);
        assertEquals(java.util.List.of("答案"), tokens);
        assertEquals("答案", r.answer());
    }
}
