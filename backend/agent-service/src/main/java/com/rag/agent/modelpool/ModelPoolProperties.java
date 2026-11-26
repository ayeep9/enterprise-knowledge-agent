package com.rag.agent.modelpool;

import lombok.Data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 模型池配置 ModelPoolProperties（P28：rag.model.route.*，Nacos 热刷新）
 * ----------------------------------------------------------------------------
 * 结构（Nacos rag-gateway.yaml 片段）：
 *   rag.model.route.enabled: true
 *   rag.model.route.health-interval-seconds: 30
 *   rag.model.route.breaker.failure-threshold: 3
 *   rag.model.route.pools.spring-ai-alibaba[0].id: qwen3-4b
 *   rag.model.route.pools.spring-ai-alibaba[0].model: qwen3-4b:latest
 *   rag.model.route.pools.spring-ai-alibaba[0].weight: 70
 *   rag.model.route.sticky[0].user-ids: [alice]
 *   rag.model.route.sticky[0].model-id: qwen3-8b
 *
 * 说明：pools 以引擎名为 key，两套引擎模型池完全隔离（硬约束 3）。
 * 绑定由 {@link ModelRouteSettings} 用 Binder 每次按需重绑，避免 @RefreshScope
 * 代理在路由热点路径上的额外开销。
 * ============================================================================
 */
@Data
public class ModelPoolProperties {

    /** 路由总开关：false = 关闭路由层，回退原有单模型直连（软回滚开关）。 */
    private boolean enabled = true;

    /** 健康探测周期（秒），最小 5。 */
    private int healthIntervalSeconds = 30;

    /** 熔断参数。 */
    private Breaker breaker = new Breaker();

    /** 引擎 → 模型列表；未配置的引擎按原有默认模型直连。 */
    private Map<String, List<ModelEndpoint>> pools = new LinkedHashMap<>();

    /** 标签/固定路由规则（用户、会话、空间 → 指定模型）。 */
    private List<StickyRule> sticky = new ArrayList<>();

    /** 单个模型端点。 */
    @Data
    public static class ModelEndpoint {

        /** 模型标识（指标 model_id / 运维切换的唯一键）。 */
        private String id;

        /** 提供方（ollama / deepseek / qwen / openai 等，指标 model_provider）。 */
        private String provider = "ollama";

        /** OpenAI 兼容 base-url；为空则复用 rag.llm.base-url。 */
        private String baseUrl;

        /** API Key；为空则复用 rag.llm.api-key。 */
        private String apiKey;

        /** 实际模型名（如 qwen3-4b:latest）；为空则复用 rag.llm.model。 */
        private String model;

        /** 权重（权重随机分流；0 = 不参与常规分流，仅作降级备用）。 */
        private int weight = 1;

        /** 优先级（越小越优先；全熔断时按优先级降级）。 */
        private int priority = 0;

        /** 模型标签（tag 路由扩展用）。 */
        private List<String> tags = new ArrayList<>();

        /** 单次调用读取超时（秒）。 */
        private int timeoutSeconds = 120;

        /** 采样温度。 */
        private double temperature = 0.1;

        /** 是否参与健康探测。 */
        private boolean healthCheck = true;
    }

    /** 固定/标签路由规则。 */
    @Data
    public static class StickyRule {

        /** 规则名（审计/状态展示用）。 */
        private String name;

        /** 命中后强制使用的模型 id。 */
        private String modelId;

        /** 用户 id 列表。 */
        private List<String> userIds = new ArrayList<>();

        /** 会话 id 列表（字符串比较，兼容 Long）。 */
        private List<String> sessionIds = new ArrayList<>();

        /** 空间 id 列表。 */
        private List<String> spaces = new ArrayList<>();
    }

    /** 熔断参数（单机内存级）。 */
    @Data
    public static class Breaker {

        /** 连续失败阈值。 */
        private int failureThreshold = 3;

        /** 熔断保持时长（秒），到期进入半开。 */
        private int openSeconds = 30;

        /** 半开期连续成功探测次数，达到即闭合。 */
        private int halfOpenProbes = 2;

        /** 单次调用超时阈值（毫秒）：超过按失败计入熔断（不算异常也计失败）。 */
        private long timeoutMs = 60000;

        /** 滑动窗口失败率阈值（0~1）。 */
        private double failureRateThreshold = 0.5;

        /** 滑动窗口大小（样本数）。 */
        private int windowSize = 10;
    }
}
