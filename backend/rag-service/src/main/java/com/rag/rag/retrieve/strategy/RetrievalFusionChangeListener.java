package com.rag.rag.retrieve.strategy;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cloud.context.scope.refresh.RefreshScopeRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;

import java.util.Collection;
import java.util.List;

/**
 * ============================================================================
 * 融合配置变更监听器 RetrievalFusionChangeListener（P21，门禁②⑩）
 * ----------------------------------------------------------------------------
 * 监听两类事件后重读参数快照：
 *   - {@link EnvironmentChangeEvent}：Nacos 配置变更（Spring Cloud 发布）；
 *   - {@link RefreshScopeRefreshedEvent}：@RefreshScope 刷新完成。
 *
 * 判据不是「哪个 key 变了」，而是**参数签名是否变化**（策略名/权重/k/归一化/灰度）。
 * 好处：Nacos 下发无关键（如 P8/P9 参数）不会产生噪音审计；改权重一定留痕。
 *
 * 审计出口 {@link FusionAuditSink} 由 rag-kb 实现（ObjectProvider 允许缺失），
 * 事件类型：STRATEGY_CHANGED（策略名变化）/ PARAMS_CHANGED（仅参数变化）。
 * ============================================================================
 */
@Slf4j
public class RetrievalFusionChangeListener {

    private final RetrievalFusionSettings settings;

    private final ObjectProvider<FusionAuditSink> auditSink;

    private volatile String lastSignature;

    private volatile String lastStrategy;

    /**
     * 构造并以「启动时快照」为比较基线（启动本身不算变更，不产生审计）。
     *
     * @param settings  参数读取器
     * @param auditSink 审计出口（可缺失）
     */
    public RetrievalFusionChangeListener(RetrievalFusionSettings settings,
                                         ObjectProvider<FusionAuditSink> auditSink) {
        this.settings = settings;
        this.auditSink = auditSink;
        FusionParam p = settings.current();
        this.lastSignature = p.signature();
        this.lastStrategy = p.name();
    }

    /**
     * Nacos/Environment 变更回调。
     *
     * @param event 环境变更事件（key 列表仅用于日志）
     */
    @EventListener
    public void onEnvironmentChange(org.springframework.cloud.context.environment.EnvironmentChangeEvent event) {
        onChange(event == null ? List.of() : event.getKeys());
    }

    /**
     * @RefreshScope 刷新完成回调（覆盖不经过 EnvironmentChangeEvent 的刷新路径）。
     *
     * @param event 刷新事件（可为 null）
     */
    @EventListener
    public void onRefreshScopeRefreshed(RefreshScopeRefreshedEvent event) {
        onChange(List.of());
    }

    private synchronized void onChange(Collection<String> keys) {
        FusionParam p;
        try {
            p = settings.current();
        } catch (Exception e) {
            log.warn("[FusionStrategy] 参数重读失败（保留上次生效参数） err={}", e.getMessage());
            return;
        }
        String sig = p.signature();
        if (sig.equals(lastSignature)) {
            return;
        }
        String oldSig = lastSignature;
        String oldStrategy = lastStrategy;
        lastSignature = sig;
        lastStrategy = p.name();
        String event = oldStrategy.equals(p.name()) ? "PARAMS_CHANGED" : "STRATEGY_CHANGED";
        log.info("[FusionStrategy] 配置变更 {} strategy: {} -> {} 参数={} signature: {} -> {} keys={}",
                event, oldStrategy, p.name(), p.describe(), oldSig, sig, keys);
        try {
            FusionAuditSink sink = auditSink == null ? null : auditSink.getIfAvailable();
            if (sink != null) {
                sink.onFusionConfigChanged(event, oldSig, sig, p);
            }
        } catch (Exception e) {
            log.warn("[FusionStrategy] 变更审计失败（不影响检索） err={}", e.getMessage());
        }
    }

    /** 最近一次签名（状态接口/单测可读）。 */
    public String lastSignature() {
        return lastSignature;
    }

    /** 最近一次策略名（状态接口/单测可读）。 */
    public String lastStrategy() {
        return lastStrategy;
    }
}
