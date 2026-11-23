package com.rag.rag.retrieve.experiment;

import com.rag.rag.retrieve.experiment.model.ExperimentSpec;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 * 检索 A/B 实验配置 RetrievalExperimentProperties（P22 交付物 4）
 * ----------------------------------------------------------------------------
 * 前缀 `rag.retrieval.experiment`。整块由 Nacos 下发（rag-gateway.yaml），
 * @ConfigurationProperties 由 Spring Cloud 的 ConfigurationPropertiesRebinder 在
 * 配置变更时重绑定 —— 因此**改占比/开关/variants 参数免重启**（门禁⑤）。
 *
 * 总开关默认 false：新框架默认旁路，不改变 P21 线上行为；要用实验必须显式打开。
 * 总开关是**运行期判定**（不是条件装配）：这样 Nacos 关→开都免重启，
 * 代价是切面始终存在（未启用时只做一次 volatile 读，纳秒级）。
 * ============================================================================
 */
@Data
@ConfigurationProperties(prefix = "rag.retrieval.experiment")
public class RetrievalExperimentProperties {

    /** 实验框架总开关（false=全部检索走基线，缓存 key 回到 P21 的 8 段结构）。 */
    private boolean enabled = false;

    /** 默认分桶维度：query（同一问句稳定同组）| user | kb。 */
    private String bucketBy = "query";

    /** 是否采集 kb.retrieval.experiment.* 指标。 */
    private boolean metricsEnabled = true;

    /** 是否写实验变更审计（创建/切量/启停/参数变更）。 */
    private boolean auditEnabled = true;

    /** 单实验最大版本数（防御性上限，超出拒绝加载）。 */
    private int maxVariants = 5;

    /** 实验定义列表（Nacos 下发）。 */
    private List<ExperimentSpec> experiments = new ArrayList<>();

    /** 实验列表（永不为 null）。 */
    public List<ExperimentSpec> experimentsOrEmpty() {
        return experiments == null ? List.of() : experiments;
    }

    /** 按 expId 查实验定义（无则 null）。 */
    public ExperimentSpec find(String expId) {
        if (expId == null) {
            return null;
        }
        for (ExperimentSpec s : experimentsOrEmpty()) {
            if (s != null && expId.equals(s.getExpId())) {
                return s;
            }
        }
        return null;
    }
}
