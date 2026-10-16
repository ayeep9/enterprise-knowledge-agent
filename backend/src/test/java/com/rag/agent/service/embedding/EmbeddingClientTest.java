package com.rag.agent.service.embedding;

import com.rag.agent.config.EmbeddingProperties;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OpenAiCompatEmbeddingClient 单元测试：
 * 用 MockWebServer 模拟 OpenAI 兼容 /v1/embeddings，不依赖真实 Ollama。
 */
class EmbeddingClientTest {

    /** Mock 服务 */
    private MockWebServer server;

    /** 被测客户端 */
    private OpenAiCompatEmbeddingClient client;

    /**
     * 启动 MockWebServer 并装配客户端。
     *
     * @throws Exception 启动异常
     */
    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        EmbeddingProperties props = new EmbeddingProperties();
        props.setBaseUrl(server.url("/v1").toString());
        props.setModel("bge-m3");
        props.setDimension(1024);
        com.rag.agent.config.ToolProperties toolProps = new com.rag.agent.config.ToolProperties();
        toolProps.setRetryBackoffMs(0);
        client = new OpenAiCompatEmbeddingClient(props, WebClient.builder(),
                new com.rag.agent.service.tool.ResilientExecutor(toolProps));
        // 绕过 @PostConstruct，直接指向 Mock
        client.setWebClient(WebClient.builder().baseUrl(server.url("/v1").toString()).build());
    }

    /**
     * 关闭 Mock。
     *
     * @throws Exception 关闭异常
     */
    @AfterEach
    void tearDown() throws Exception {
        server.shutdown();
    }

    @Test
    void embed_parsesOpenAiCompatResponse() {
        // Mock /v1/embeddings 响应
        String body = "{\"data\":[{\"embedding\":[0.1,0.2,0.3],\"index\":0},"
                + "{\"embedding\":[0.4,0.5,0.6],\"index\":1}]}";
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody(body));

        List<List<Float>> out = client.embed(List.of("第一段", "第二段"));
        assertEquals(2, out.size());
        assertEquals(3, out.get(0).size());
        assertEquals(0.1f, out.get(0).get(0), 1e-6);
        assertEquals(0.6f, out.get(1).get(2), 1e-6);
        assertEquals(1024, client.dimension());
    }

    @Test
    void embed_sendsCorrectRequestPathAndBody() throws InterruptedException {
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("{\"data\":[{\"embedding\":[0.1]}]}"));
        client.embed(List.of("hello"));

        RecordedRequest req = server.takeRequest();
        assertEquals("POST", req.getMethod());
        assertTrue(req.getPath().endsWith("/embeddings"), "应请求 /v1/embeddings");
        String reqBody = req.getBody().readUtf8();
        assertTrue(reqBody.contains("bge-m3"), "请求体应带 model");
        assertTrue(reqBody.contains("hello"), "请求体应带 input");
    }
}
