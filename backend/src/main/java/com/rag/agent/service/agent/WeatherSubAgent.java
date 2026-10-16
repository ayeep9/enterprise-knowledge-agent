package com.rag.agent.service.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.agent.service.llm.Usage;
import com.rag.agent.service.obs.TokenUsageRecorder;
import com.rag.agent.service.tool.WeatherTool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 天气子代理 WeatherSubAgent（P3：独立通道调用天气工具，只返回精简摘要）
 * ----------------------------------------------------------------------------
 * 职责：
 *   1. 从天气类问句中抽取城市名（演示：关键词剥离法）；
 *   2. 调用 {@link WeatherTool}（Open-Meteo）拿天气 JSON；
 *   3. 提炼 ≤200 字中文天气摘要返回 MainAgent（原始 API JSON 不进主上下文）。
 *
 * 演示代码（Demo）：
 *   - 城市抽取用确定性关键词剥离（「乌鲁木齐今天天气怎么样」→「乌鲁木齐」）；
 * 生产推荐写法（Prod）：
 *   - 城市槽位抽取改用 LLM NER 或地址库解析；
 *   - 天气摘要直接用工具 summary 字段，避免二次 LLM 调用省 token；
 *   - 加城市+日期缓存，避免打爆免费 API。
 */
@Slf4j
@Component
public class WeatherSubAgent {

    /** 摘要最大字符数 */
    private static final int SUMMARY_MAX_CHARS = 200;

    /** 问句中需要剥离的天气类关键词（按长度降序替换，避免部分误伤） */
    private static final String[] STOP_WORDS = {
            "今天天气怎么样", "今天天气如何", "天气怎么样", "天气如何",
            "今天气温", "今天天气", "气温多少度", "温度多少度",
            "会不会下雨", "下雨吗", "冷不冷", "热不热", "天气", "气温",
            "今天", "现在", "怎么样", "如何", "请问", "查询", "一下", "的"
    };

    /** 天气工具 */
    private final WeatherTool weatherTool;

    /** 工具留痕 */
    private final TokenUsageRecorder recorder;

    /** JSON 解析 */
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Spring 构造注入。
     *
     * @param weatherTool 天气工具
     * @param recorder     工具留痕
     */
    public WeatherSubAgent(WeatherTool weatherTool, TokenUsageRecorder recorder) {
        this.weatherTool = weatherTool;
        this.recorder = recorder;
    }

    /**
     * 执行天气子代理链路。
     *
     * @param query 用户问题（已判定为 WEATHER 意图）
     * @return 子代理结果（摘要；无 LLM 调用故 usage=EMPTY）
     */
    public SubAgentResult run(String query) {
        long start = System.currentTimeMillis();
        String city = extractCity(query);
        if (city.isBlank()) {
            return new SubAgentResult("WEATHER",
                    "资料未提及：未能从问题中识别城市名，请告知城市。",
                    List.of(), Usage.EMPTY, false);
        }
        Map<String, Object> toolArgs = new LinkedHashMap<>();
        toolArgs.put("city", city);
        String raw = weatherTool.execute(toolArgs);
        String summary = parseSummary(raw);
        recorder.record(null, null, "weather_forecast",
                Map.of("city", city), raw, System.currentTimeMillis() - start);
        log.info("[WeatherSubAgent] city={} -> {}", city, summary);
        return new SubAgentResult("WEATHER", summary, List.of(), Usage.EMPTY, false);
    }

    /**
     * 从问句中剥离天气关键词抽出城市名（演示确定性规则）。
     *
     * @param query 用户问题
     * @return 城市名（可能为空串）
     */
    String extractCity(String query) {
        if (query == null) {
            return "";
        }
        String s = query.trim();
        for (String kw : STOP_WORDS) {
            s = s.replace(kw, " ");
        }
        return s.replaceAll("[\\s?？,，。!！]", "").trim();
    }

    /**
     * 解析天气工具 JSON 输出为精简中文摘要。
     *
     * @param raw 工具输出文本
     * @return 摘要（非 JSON 错误文本原样截断返回）
     */
    private String parseSummary(String raw) {
        String summary;
        try {
            JsonNode node = mapper.readTree(raw);
            summary = node.has("summary") ? node.get("summary").asText() : raw;
        } catch (Exception e) {
            // 工具返回的是错误话术（如城市未找到/服务不可用），原样作为摘要
            summary = raw == null ? "天气服务暂不可用。" : raw;
        }
        if (summary.length() > SUMMARY_MAX_CHARS) {
            summary = summary.substring(0, SUMMARY_MAX_CHARS);
        }
        return summary;
    }
}
