package com.rag.agent.service.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.agent.config.ToolProperties;
import com.rag.agent.config.WeatherProperties;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 天气查询工具 WeatherTool（Open-Meteo，无 key，契约 §2）
 * ----------------------------------------------------------------------------
 * 链路：
 *   城市名 → geocoding-api（name+count=3+language=zh，中文城市名 URL 模板编码）
 *         → 失败/空结果时查内置中文城市坐标兜底表（演示确定性）
 *         → api.open-meteo.com/v1/forecast（daily 最高/最低温/天气码/风速 + current_weather 当前温度）
 *         → 精简中文摘要 JSON 回灌给 LLM。
 *
 * 演示代码（Demo）：
 *   - 内置兜底表仅覆盖 10 个常见城市；无重试/无缓存；
 * 生产推荐写法（Prod）：
 *   - 兜底替换为行政区划服务（民政部行政区划库 / 高德地理编码），
 *   - geo 与 forecast 结果按 城市+日期 双层缓存（Caffeine），
 *   - 付费气象 API 拿小时级降水概率与预警。
 */
@Slf4j
@Component
public class WeatherTool implements Tool {

    /** 天气 API 配置 */
    private final WeatherProperties props;

    /** WebClient Builder */
    private final WebClient.Builder webClientBuilder;

    /** P2 项6：统一重试/超时防护（天气为只读工具，允许瞬态重试） */
    private final ResilientExecutor resilient;

    /** P2 项6：工具超时配置 */
    private final ToolProperties toolProps;

    /** 实际 WebClient */
    private WebClient webClient;

    /** JSON 序列化 */
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * 内置中文城市坐标兜底表（演示：地理编码失败时查表，保证冒烟确定性）。
     * key=城市名，value=[纬度, 经度]；生产应替换为行政区划服务。
     */
    private static final Map<String, double[]> CITY_TABLE = new LinkedHashMap<>();

    static {
        CITY_TABLE.put("北京", new double[]{39.9042, 116.4074});
        CITY_TABLE.put("上海", new double[]{31.2304, 121.4737});
        CITY_TABLE.put("广州", new double[]{23.1291, 113.2644});
        CITY_TABLE.put("深圳", new double[]{22.5431, 114.0579});
        CITY_TABLE.put("杭州", new double[]{30.2741, 120.1551});
        CITY_TABLE.put("成都", new double[]{30.5728, 104.0668});
        CITY_TABLE.put("西安", new double[]{34.3416, 108.9398});
        CITY_TABLE.put("武汉", new double[]{30.5928, 114.3055});
        CITY_TABLE.put("长沙", new double[]{28.2282, 112.9388});
        CITY_TABLE.put("乌鲁木齐", new double[]{43.8256, 87.6168});
    }

    /**
     * Spring 构造注入。
     *
     * @param props            天气配置
     * @param webClientBuilder 共享 Builder
     * @param resilient        P2 项6 重试防护
     * @param toolProps        P2 项6 工具超时配置
     */
    public WeatherTool(WeatherProperties props, WebClient.Builder webClientBuilder,
                       ResilientExecutor resilient, ToolProperties toolProps) {
        this.props = props;
        this.webClientBuilder = webClientBuilder;
        this.resilient = resilient;
        this.toolProps = toolProps;
    }

    /** 启动时构建 WebClient。 */
    @PostConstruct
    public void init() {
        this.webClient = webClientBuilder.build();
    }

    /**
     * 测试包可见：指向 MockWebServer（覆盖 geo/forecast 两个 URL）。
     *
     * @param geoUrl      地理编码地址
     * @param forecastUrl 预报地址
     */
    void setEndpointsForTest(String geoUrl, String forecastUrl) {
        this.webClient = WebClient.builder().build();
        this.testGeoUrl = geoUrl;
        this.testForecastUrl = forecastUrl;
    }

    /** 测试用覆盖地址（非 null 时优先使用） */
    private String testGeoUrl;

    /** 测试用覆盖地址 */
    private String testForecastUrl;

    /** 工具名 */
    @Override
    public String name() {
        return "weather_forecast";
    }

    /** 工具描述 */
    @Override
    public String description() {
        return "查询指定城市今天的天气预报（最高温、最低温、当前温度、天气现象、风速）。"
                + "用户问天气、气温、下雨、冷不热时使用。参数 city 为中文城市名。";
    }

    /** 参数 schema */
    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("city", Map.of("type", "string", "description", "中文城市名，如：乌鲁木齐、北京"));
        return p;
    }

    /**
     * 执行天气查询。
     *
     * @param args {city: 城市名}
     * @return 精简中文摘要 JSON；任何失败返回可解释错误文本
     */
    @Override
    public String execute(Map<String, Object> args) {
        String city = String.valueOf(args.getOrDefault("city", "")).trim();
        if (city.isBlank() || "null".equals(city)) {
            return "参数缺失：需要 city（城市名）。";
        }
        try {
            // 1) 地理编码：URI 模板变量由 WebClient 负责中文 URL 编码（手拼字符串会丢编码）
            // P2 项6：只读调用包进 ResilientExecutor（瞬态错误重试），超时用 rag.tool.timeout-seconds
            double lat;
            double lon;
            String realName;
            JsonNode geo = resilient.execute("weather-geocode", true, () ->
                    webClient.get()
                    .uri(geoUrl() + "?name={name}&count={count}&language={lang}&format=json",
                            city, 3, "zh")
                    .retrieve().bodyToMono(JsonNode.class).block(Duration.ofSeconds(toolProps.getTimeoutSeconds())));

            if (geo != null && geo.has("results") && !geo.get("results").isEmpty()) {
                JsonNode first = geo.get("results").get(0);
                lat = first.get("latitude").asDouble();
                lon = first.get("longitude").asDouble();
                realName = first.path("name").asText(city);
            } else {
                // 2) 地理编码空结果 → 内置城市坐标兜底表（演示确定性）
                double[] coords = CITY_TABLE.get(city);
                if (coords == null) {
                    return "未找到城市「" + city + "」的地理坐标，请确认城市名。";
                }
                lat = coords[0];
                lon = coords[1];
                realName = city;
                log.info("[WeatherTool] geo 空结果，命中兜底表 city={} -> {},{}", city, lat, lon);
            }

            // 3) 天气预报：daily 今日极值 + current_weather 当前温度
            String daily = "temperature_2m_max,temperature_2m_min,weathercode,windspeed_10m_max";
            // P2 项6：同样包重试 + 统一超时
            JsonNode fc = resilient.execute("weather-forecast", true, () ->
                    webClient.get()
                    .uri(forecastUrl() + "?latitude={lat}&longitude={lon}&daily={daily}"
                                    + "&current_weather=true&timezone=auto&forecast_days=1",
                            lat, lon, daily)
                    .retrieve().bodyToMono(JsonNode.class).block(Duration.ofSeconds(toolProps.getTimeoutSeconds())));
            if (fc == null || !fc.has("daily")) {
                return "天气服务暂时不可用（forecast 空响应），请稍后再试。";
            }
            JsonNode dailyNode = fc.get("daily");
            String date = dailyNode.path("time").path(0).asText("今天");
            double maxT = dailyNode.path("temperature_2m_max").path(0).asDouble();
            double minT = dailyNode.path("temperature_2m_min").path(0).asDouble();
            int code = dailyNode.path("weathercode").path(0).asInt();
            double wind = dailyNode.path("windspeed_10m_max").path(0).asDouble();
            // 当前温度：优先取 current_weather（缺失时退化为日均）
            double currentT = fc.has("current_weather")
                    ? fc.get("current_weather").path("temperature").asDouble((maxT + minT) / 2)
                    : (maxT + minT) / 2;
            String sky = weatherText(code);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("city", realName);
            out.put("date", date);
            out.put("weather", sky);
            out.put("currentTemp", currentT);
            out.put("maxTemp", maxT);
            out.put("minTemp", minT);
            out.put("windMaxKmh", wind);
            out.put("summary", realName + "今日" + sky + "，当前" + currentT + "℃，"
                    + minT + "~" + maxT + "℃，最大风速 " + wind + " km/h。");
            log.info("[WeatherTool] city={} -> 当前{}℃, {}~{}℃", realName, currentT, minT, maxT);
            return mapper.writeValueAsString(out);
        } catch (Exception e) {
            // 演示代码：异常转可解释文本，Agent 可直接转述给用户
            log.warn("[WeatherTool] 查询失败 city={}: {}", city, e.getMessage());
            return "天气服务调用失败：" + e.getMessage() + "（Open-Meteo 免费服务暂不可达）。";
        }
    }

    /**
     * 选择地理编码地址（测试覆盖优先）。
     */
    private String geoUrl() {
        return testGeoUrl != null ? testGeoUrl : props.getGeoUrl();
    }

    /**
     * 选择预报地址（测试覆盖优先）。
     */
    private String forecastUrl() {
        return testForecastUrl != null ? testForecastUrl : props.getForecastUrl();
    }

    /**
     * WMO weathercode → 中文天气现象（Open-Meteo 约定码表）。
     *
     * @param code WMO 天气码
     * @return 中文描述
     */
    private String weatherText(int code) {
        if (code == 0) {
            return "晴";
        }
        if (code == 1) {
            return "大部晴朗";
        }
        if (code == 2) {
            return "多云";
        }
        if (code == 3) {
            return "阴";
        }
        if (code == 45 || code == 48) {
            return "有雾";
        }
        if (code >= 51 && code <= 57) {
            return "毛毛雨";
        }
        if (code == 61) {
            return "小雨";
        }
        if (code == 63) {
            return "中雨";
        }
        if (code == 65) {
            return "大雨";
        }
        if (code >= 66 && code <= 67) {
            return "冻雨";
        }
        if (code >= 71 && code <= 77) {
            return "有雪";
        }
        if (code >= 80 && code <= 82) {
            return "阵雨";
        }
        if (code >= 85 && code <= 86) {
            return "大雪";
        }
        if (code >= 95 && code <= 99) {
            return "有雷暴";
        }
        return "天气现象待定";
    }
}
