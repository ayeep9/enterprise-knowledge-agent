package com.rag.agent.service.tool;

import com.rag.agent.config.ToolProperties;
import com.rag.agent.config.WeatherProperties;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WeatherTool 单元测试：MockWebServer 模拟 Open-Meteo 地理编码 + 预报接口，
 * 不依赖真实网络。覆盖：geo 命中路径 / geo 空结果走内置兜底表 / 未知城市报错。
 */
class WeatherToolTest {

    /** Mock 服务 */
    private MockWebServer server;

    /** 被测工具 */
    private WeatherTool tool;

    /**
     * 启动 MockWebServer 并把两个端点都指向它。
     *
     * @throws Exception 启动异常
     */
    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        tool = new WeatherTool(new WeatherProperties(), WebClient.builder(),
                new ResilientExecutor(new ToolProperties()), new ToolProperties());
        // 绕过 @PostConstruct，端点指向 MockWebServer
        tool.setEndpointsForTest(server.url("/geo").toString(), server.url("/fc").toString());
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

    /**
     * 预报响应 Mock（含 daily 极值 + current_weather 当前温度）。
     *
     * @return JSON 字符串
     */
    private String forecastBody() {
        return "{\"daily\":{\"time\":[\"2026-10-14\"],\"temperature_2m_max\":[15.2],"
                + "\"temperature_2m_min\":[3.1],\"weathercode\":[0],\"windspeed_10m_max\":[12.4]},"
                + "\"current_weather\":{\"temperature\":10.8,\"weathercode\":0,\"windspeed\":8.1}}";
    }

    @Test
    void knownCity_returnsChineseSummary() {
        // 地理编码命中
        server.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody(
                "{\"results\":[{\"name\":\"乌鲁木齐\",\"latitude\":43.82,\"longitude\":87.62}]}"));
        server.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody(forecastBody()));

        String out = tool.execute(Map.of("city", "乌鲁木齐"));
        assertTrue(out.contains("乌鲁木齐"), "摘要应包含城市名");
        assertTrue(out.contains("15.2"), "摘要应包含最高温");
        assertTrue(out.contains("晴"), "weathercode=0 应为晴");
    }

    @Test
    void geoEmpty_fallsBackToBuiltinCityTable() {
        // geo 返回空结果 → 应查内置兜底表（乌鲁木齐在表内）→ 继续请求 forecast
        server.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody(
                "{\"results\":[]}"));
        server.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody(forecastBody()));

        String out = tool.execute(Map.of("city", "乌鲁木齐"));
        assertTrue(out.contains("乌鲁木齐"), "兜底表命中后仍应返回城市天气");
        assertTrue(out.contains("15.2"), "应返回温度数据");
    }

    @Test
    void unknownCity_notInTable_returnsError() {
        server.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody(
                "{\"results\":[]}"));
        String out = tool.execute(Map.of("city", "不存在的城市名xyz"));
        assertTrue(out.contains("未找到城市"), "既无 geo 结果也不在兜底表应报错");
    }

    @Test
    void missingCityArg_returnsParameterError() {
        String out = tool.execute(Map.of());
        assertTrue(out.contains("参数缺失"), "缺 city 参数应提示");
        assertFalse(server.getRequestCount() > 0, "缺参数时不应发起 HTTP 请求");
    }
}
