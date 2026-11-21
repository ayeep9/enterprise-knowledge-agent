package com.rag.agent.toolkit.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 工具中心配置 ToolProperties（P11，前缀 ai.agent.toolkit）
 * ----------------------------------------------------------------------------
 * 全部键由 Nacos 托管、支持热刷新（ConfigurationPropertiesRebinder 就地重绑定）：
 *   - enabled / tools.&lt;name&gt;.enabled：总开关 + 单工具开关（热生效，无需重启）；
 *   - rate-limit.*：限流默认阈值与是否按用户分桶；
 *   - tools.&lt;name&gt;.allowed-users / rate-limit-per-minute：单工具白名单与阈值覆盖；
 *   - demo.*：示例 Agent 的最大工具轮次与会话记忆窗口；
 *   - log.max-chars：入参/出参摘要最大字符数（脱敏后截断）。
 *
 * 工具元信息（名称/描述/Schema）来自类注解，变更需重启（扫描期固化）。
 * ============================================================================
 */
@Data
@ConfigurationProperties(prefix = "ai.agent.toolkit")
public class ToolProperties {

    /** 工具中心总开关：false = 注册中心不加载/不暴露任何工具，Agent 退化为纯文本问答。 */
    private boolean enabled = true;

    /** 工具扫描包前缀（逗号分隔），默认 com.rag 覆盖全部业务模块。 */
    private String scanPackages = "com.rag";

    /** 限流配置。 */
    private RateLimit rateLimit = new RateLimit();

    /** 日志摘要配置。 */
    private Log log = new Log();

    /** 示例 Agent 配置。 */
    private Demo demo = new Demo();

    /** 审计配置（P12：持久化审计日志 + 查询接口开关）。 */
    private Audit audit = new Audit();

    /** 单工具覆盖配置，key = 工具名。 */
    private Map<String, ToolConfig> tools = new LinkedHashMap<>();

    /**
     * 判断单个工具是否启用（注解 + Nacos 覆盖）。
     *
     * @param toolName 工具名
     * @param annotationEnabled 注解级开关
     * @return true = 可见/可调用
     */
    public boolean isToolEnabled(String toolName, boolean annotationEnabled) {
        if (!annotationEnabled) {
            return false;
        }
        ToolConfig cfg = tools.get(toolName);
        return cfg == null || cfg.getEnabled() == null || cfg.getEnabled();
    }

    /**
     * 单工具白名单（空 = 不限制）。
     *
     * @param toolName 工具名
     * @return 白名单用户列表（永不为 null）
     */
    public List<String> allowedUsers(String toolName) {
        ToolConfig cfg = tools.get(toolName);
        return cfg == null || cfg.getAllowedUsers() == null ? List.of() : cfg.getAllowedUsers();
    }

    /**
     * 单工具额外脱敏字段（Nacos 下发，与注解 redactFields 合并）。
     *
     * @param toolName 工具名
     * @return 字段名列表（永不为 null）
     */
    public List<String> redactFields(String toolName) {
        ToolConfig cfg = tools.get(toolName);
        return cfg == null || cfg.getRedactFields() == null ? List.of() : cfg.getRedactFields();
    }

    /**
     * 单工具限流覆盖值。
     *
     * @param toolName 工具名
     * @return 覆盖阈值；null = 未配置
     */
    public Integer rateLimitOverride(String toolName) {
        ToolConfig cfg = tools.get(toolName);
        return cfg == null ? null : cfg.getRateLimitPerMinute();
    }

    /** 限流配置。 */
    @Data
    public static class RateLimit {

        /** 默认单用户每分钟调用上限（&lt;=0 = 不限流）。 */
        private int defaultPerMinute = 60;

        /** true = 按「用户 + 工具」分桶；false = 全局共享计数。 */
        private boolean perUser = true;

        /** P12：Redis 分布式限流配置。 */
        private Distributed distributed = new Distributed();

        /** Redis 分布式限流配置（多 gateway 实例共享计数）。 */
        @Data
        public static class Distributed {

            /** true = 优先 Redis 分布式滑动窗口；false = 强制单机（热生效）。 */
            private boolean enabled = true;

            /** Redis key 前缀（契约：agent:tool:ratelimit）。 */
            private String keyPrefix = "agent:tool:ratelimit";
        }
    }

    /** 日志摘要配置。 */
    @Data
    public static class Log {

        /** 入参/出参摘要最大字符数（脱敏后再截断）。 */
        private int maxChars = 120;
    }

    /** 审计配置（P12）。 */
    @Data
    public static class Audit {

        /** true = 工具调用审计异步落库；false = 完全不入库（热生效）。 */
        private boolean enabled = true;

        /** true = 开放 /internal/tool-audit/list 查询；false = 接口 503（热生效）。 */
        private boolean queryEnabled = true;

        /** 单页最大条数（防大页拖库）。 */
        private int maxPageSize = 100;
    }

    /** 示例 Agent 配置。 */
    @Data
    public static class Demo {

        /** 是否开放 /internal/tool-agent/*（false = 接口返回 503）。 */
        private boolean enabled = true;

        /** 单次问答最大工具调用轮次（防止模型死循环）。 */
        private int maxToolInvocations = 4;

        /** 每会话记忆窗口消息数。 */
        private int maxMemoryMessages = 10;
    }

    /** 单工具配置。 */
    @Data
    public static class ToolConfig {

        /** 启用状态（null = 继承注解开关）。 */
        private Boolean enabled;

        /** 用户白名单（空 = 不限制）。 */
        private List<String> allowedUsers = new ArrayList<>();

        /** 每分钟限流阈值覆盖（null = 用默认值）。 */
        private Integer rateLimitPerMinute;

        /** 额外脱敏字段名（大小写不敏感）。 */
        private List<String> redactFields = new ArrayList<>();
    }
}
