package com.rag.rag.retrieve;

import com.rag.rag.config.RetrievalProperties;
import com.rag.rag.retrieve.experiment.ExperimentContext;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.context.config.annotation.RefreshScope;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * 检索参数管理器 RetrievalSettings（P8 新增，热刷新双保障之一）
 * ----------------------------------------------------------------------------
 * 设计要点（对应 P8 硬性约束 2：热刷新不得引发 Bean 反复重建、不得泄漏）：
 *   1. **只重建这一个极小 Bean**：本类标注 @RefreshScope，Nacos 刷新时 Spring 仅销毁/重建
 *      本实例（字段数十个字节），HybridRetriever、策略、重排器、MilvusClient 均不重建；
 *   2. **快照替换而非原地修改**：内部 volatile 引用指向不可变 RetrievalParams，
 *      重建/刷新即换引用，读请求无锁、无中间态；
 *   3. **双通道取值**：Environment（Nacos 即时可见）优先，RetrievalProperties（重绑定后）兜底，
 *      避免刷新事件时序不同步导致个别字段取旧值；
 *   4. **可观测**：刷新时打印旧值→新值，便于门禁③取证（无需重启即可见）。
 *
 * 与 RetrievalConfigRefreshListener 的分工：
 *   - 本类：提供 current()/refresh()，并作为 @RefreshScope 重建入口；
 *   - 监听器：在 EnvironmentChangeEvent / RefreshScopeRefreshedEvent 时主动调用 refresh()，
 *     即使某些运行形态未触发 refresh scope 代理，也能立刻换快照并打日志。
 *
 * 演示代码（Demo）：单实例进程内参数；生产推荐写法（Prod）：参数快照可加版本号，
 *   随检索日志一并落库，便于「某次回答用了哪套参数」的追溯。
 * ============================================================================
 */
@Slf4j
@Component
@RefreshScope
public class RetrievalSettings {

    /** Spring Environment（Nacos 配置的最终载体，可为 null 表示单测/固定参数模式） */
    private final Environment env;

    /** 配置绑定对象（兜底默认值） */
    private final RetrievalProperties props;

    /** 当前生效快照（volatile：刷新只换引用，读端无锁） */
    private volatile RetrievalParams params;

    /**
     * Spring 构造注入。
     *
     * @param env   Spring Environment
     * @param props 检索配置绑定对象
     */
    public RetrievalSettings(Environment env, RetrievalProperties props) {
        this.env = env;
        this.props = props;
    }

    /**
     * 固定参数模式（供不依赖 Spring 的单测与旧构造器使用）。
     *
     * @param props 检索配置
     * @return 不读 Environment 的实例
     */
    public static RetrievalSettings fixed(RetrievalProperties props) {
        return new RetrievalSettings(null, props);
    }

    /** 启动时初始化快照并打印生效参数。 */
    @PostConstruct
    public void init() {
        this.params = RetrievalParams.from(env, props);
        log.info("[RetrievalConfig] 初始化检索参数: {}", params.describe());
    }

    /**
     * 获取当前生效参数快照（无锁、O(1)）。
     *
     * @return 参数快照（未初始化时即时构建）
     */
    public RetrievalParams current() {
        RetrievalParams p = params;
        RetrievalParams base = p != null ? p : refresh();
        // P22：命中实验组时按组配置覆盖 topK/重排开关（基线/框架关闭时原样返回）
        return ExperimentContext.applyToParams(base);
    }

    /**
     * 按当前 Environment/配置重建快照；值变化时打印刷新日志。
     *
     * @return 新快照
     */
    public synchronized RetrievalParams refresh() {
        RetrievalParams old = this.params;
        RetrievalParams now = RetrievalParams.from(env, props);
        this.params = now;
        if (old == null) {
            log.info("[RetrievalConfig] 初始化检索参数: {}", now.describe());
        } else if (!old.equals(now)) {
            log.info("[RetrievalConfig] 配置热刷新生效（免重启）: {}", now.describe());
            log.info("[RetrievalConfig] 参数变更明细: {}", diff(old, now));
        } else {
            log.debug("[RetrievalConfig] 配置刷新事件到达，参数无变化");
        }
        return now;
    }

    /**
     * 参数差异描述（日志用）。
     *
     * @param a 旧快照
     * @param b 新快照
     * @return 差异文本（无差异返回 "-"）
     */
    private String diff(RetrievalParams a, RetrievalParams b) {
        StringBuilder sb = new StringBuilder();
        if (a.hybridEnabled() != b.hybridEnabled()) {
            sb.append("hybrid.enabled ").append(a.hybridEnabled()).append("->").append(b.hybridEnabled()).append("; ");
        }
        if (a.vectorTopK() != b.vectorTopK()) {
            sb.append("vector.top-k ").append(a.vectorTopK()).append("->").append(b.vectorTopK()).append("; ");
        }
        if (a.bm25TopK() != b.bm25TopK()) {
            sb.append("bm25.top-k ").append(a.bm25TopK()).append("->").append(b.bm25TopK()).append("; ");
        }
        if (!a.fusionStrategy().equals(b.fusionStrategy())) {
            sb.append("fusion.strategy ").append(a.fusionStrategy()).append("->").append(b.fusionStrategy()).append("; ");
        }
        if (Double.compare(a.alpha(), b.alpha()) != 0 || Double.compare(a.beta(), b.beta()) != 0) {
            sb.append("fusion.alpha/beta ").append(a.alpha()).append("/").append(a.beta())
                    .append("->").append(b.alpha()).append("/").append(b.beta()).append("; ");
        }
        if (a.rerankEnabled() != b.rerankEnabled()) {
            sb.append("rerank.enabled ").append(a.rerankEnabled()).append("->").append(b.rerankEnabled()).append("; ");
        }
        if (!a.rerankModel().equals(b.rerankModel())) {
            sb.append("rerank.model ").append(a.rerankModel()).append("->").append(b.rerankModel()).append("; ");
        }
        if (a.rerankTopN() != b.rerankTopN()) {
            sb.append("rerank.top-n ").append(a.rerankTopN()).append("->").append(b.rerankTopN()).append("; ");
        }
        if (a.fallbackVectorOnly() != b.fallbackVectorOnly()) {
            sb.append("fallback.vector-only ").append(a.fallbackVectorOnly()).append("->").append(b.fallbackVectorOnly()).append("; ");
        }
        return sb.length() == 0 ? "-" : sb.toString();
    }
}
