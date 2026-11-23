package com.rag.rag.retrieve.experiment;

/**
 * ============================================================================
 * 实验签名提供者 ExperimentSignatureProvider（P22 交付物 5）
 * ----------------------------------------------------------------------------
 * 与 P21 的 FusionSignatureProvider 同构：缓存 key 生成器依赖此**接口**而非
 * RetrievalExperimentRouter 具体类，好处是
 *   1) 单测可直接给 lambda 替身，不启动 Spring；
 *   2) 未装配实验框架（裁剪部署）时 key 结构回到 8 段，与 P21 完全一致。
 *
 * 返回值约定：null/blank = 不追加实验段（基线）。
 * ============================================================================
 */
public interface ExperimentSignatureProvider {

    /**
     * 当前请求命中的实验签名。
     *
     * @return sha256-12；基线/框架关闭返回 null
     */
    String experimentSignature();
}
