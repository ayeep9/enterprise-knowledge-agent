package com.rag.rag.retrieve.strategy.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 * 融合策略配置 RetrievalFusionProperties（P21）
 * ----------------------------------------------------------------------------
 * 前缀 `rag.retrieval.fusion`。注意与 P8 的 `RetrievalProperties.Fusion`（strategy/alpha/beta）
 * 共存：本类**不声明 strategy 字段**，避免与 yml 里的标量 `fusion.strategy` 冲突
 * （对象绑定遇到标量会失败）；策略名走 `fusion.name` 或 Nacos 的
 * `fusion.strategy.name`，由 {@code RetrievalFusionSettings} 直读 Environment。
 *
 * 默认值与 P8 基线保持一致：name=rrf / rrf-k=60 / 权重 0.5 / normalize=true。
 * ============================================================================
 */
@Data
@ConfigurationProperties(prefix = "rag.retrieval.fusion")
public class RetrievalFusionProperties {

    /** 融合策略总开关：false=完全不装配 SPI（回到 P8 基线，需重启生效）。 */
    private boolean enabled = true;

    /** 默认策略名（yml 用 `fusion.name`；Nacos 可下发 `fusion.strategy.name` 覆盖）。 */
    private String name = "rrf";

    /** RRF 平滑常数 k（clamp 1..1000）。 */
    private int rrfK = 60;

    /** 向量路权重（linear-weight / raw 生效，clamp 0..10）。 */
    private double vectorWeight = 0.5d;

    /** BM25 路权重（同上）。 */
    private double bm25Weight = 0.5d;

    /** 是否 min-max 归一化（linear-weight 生效）。 */
    private boolean normalize = true;

    /** 灰度启用列表：空=全部启用；非空=仅列表内策略可用，其余自动降级 RRF。 */
    private List<String> enabledStrategies = new ArrayList<>();

    /** 是否采集 Micrometer 指标（kb.retrieval.fusion.*）。 */
    private boolean metricsEnabled = true;
}
