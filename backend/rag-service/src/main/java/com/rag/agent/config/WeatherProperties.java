package com.rag.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * 天气 API 配置属性（rag.weather.*，P2 WeatherSubAgent 预留，P1 不调用）
 * ----------------------------------------------------------------------------
 * Open-Meteo 免费 API，无需 key（契约 §2）。
 */
@Data
@ConfigurationProperties(prefix = "rag.weather")
public class WeatherProperties {

    /** 天气预报接口 */
    private String forecastUrl = "https://api.open-meteo.com/v1/forecast";

    /** 地理编码接口 */
    private String geoUrl = "https://geocoding-api.open-meteo.com/v1/search";
}
