package com.rag.bridge.langchain4j.springai;

import java.util.Locale;

/**
 * ============================================================================
 * P14 OpenAI 兼容端点 URL 解析器 OpenAiCompatibleUrlResolver
 * ----------------------------------------------------------------------------
 * 修复缺陷（P13 回执登记遗留风险）：Spring AI 的 OpenAiApi 默认 completionsPath 为
 * "/v1/chat/completions"，而配置若按常见习惯写成 baseUrl="http://host:11434/v1"，
 * 最终请求会变成 "http://host:11434/v1/v1/chat/completions" → 真实 Ollama 返回 404。
 *
 * 兼容两类配置风格（不硬编码 Ollama，适用于任何 OpenAI 兼容服务）：
 *   风格 A：baseUrl 已含版本段，如 http://ollama:11434/v1
 *           → 归一为 baseUrl=http://ollama:11434 + completionsPath=/v1/chat/completions；
 *   风格 B：baseUrl 不含版本段，如 http://ollama:11434
 *           → 保持 baseUrl，并显式补 completionsPath=/v1/chat/completions。
 *
 * 同时容错：
 *   - 末尾一个或多个斜杠（http://host:11434/v1/）；
 *   - 已写全 completions 路径（http://host:11434/v1/chat/completions）；
 *   - 反向代理前缀（http://host/openai，保留前缀并追加 /v1/chat/completions）；
 *   - 缺少 scheme（ollama:11434 → http://ollama:11434）。
 *
 * 回退开关：ai.bridge.url-compat.enabled=false 时完全走旧逻辑（baseUrl 原样 + 默认路径），
 * 可复现 404 用于验证兜底与快速回滚；本类无状态、线程安全。
 * ============================================================================
 */
public final class OpenAiCompatibleUrlResolver {

    /** Spring AI OpenAiApi 默认 completionsPath。 */
    public static final String DEFAULT_COMPLETIONS_PATH = "/v1/chat/completions";

    /** Spring AI OpenAiApi 默认 embeddingsPath。 */
    public static final String DEFAULT_EMBEDDINGS_PATH = "/v1/embeddings";

    /** 版本段（仅识别路径末段，避免误伤域名中的 v1）。 */
    private static final String VERSION_SEGMENT = "/v1";

    /** 已写全的 completions 后缀。 */
    private static final String COMPLETIONS_SUFFIX = "/v1/chat/completions";

    /**
     * 解析 baseUrl。
     *
     * @param rawBaseUrl    原始配置（允许末尾斜杠/缺 scheme/空）
     * @param compatEnabled 兼容开关（false=旧拼接逻辑，保留缺陷以支持回滚验证）
     * @return 归一结果（baseUrl + 路径 + 诊断说明）
     * @throws IllegalArgumentException baseUrl 为空
     */
    public ResolvedUrl resolve(String rawBaseUrl, boolean compatEnabled) {
        if (rawBaseUrl == null || rawBaseUrl.isBlank()) {
            throw new IllegalArgumentException("ai.bridge.model.base-url 不能为空");
        }
        String original = rawBaseUrl.trim();
        String normalized = normalize(original);
        if (!compatEnabled) {
            return new ResolvedUrl(original, normalized, DEFAULT_COMPLETIONS_PATH, DEFAULT_EMBEDDINGS_PATH,
                    false, false, "url-compat 关闭：沿用旧拼接逻辑（baseUrl 原样 + 默认 /v1 路径）");
        }

        String lower = normalized.toLowerCase(Locale.ROOT);
        if (lower.endsWith(COMPLETIONS_SUFFIX)) {
            String base = stripSuffix(normalized, COMPLETIONS_SUFFIX.length());
            return new ResolvedUrl(original, base, DEFAULT_COMPLETIONS_PATH, DEFAULT_EMBEDDINGS_PATH,
                    true, true, "baseUrl 已含 /v1/chat/completions，剥离后按默认路径拼接");
        }
        if (lower.endsWith(VERSION_SEGMENT)) {
            String base = stripSuffix(normalized, VERSION_SEGMENT.length());
            return new ResolvedUrl(original, base, DEFAULT_COMPLETIONS_PATH, DEFAULT_EMBEDDINGS_PATH,
                    true, true, "baseUrl 已含 /v1，避免重复拼接：剥离版本段后用默认 /v1 路径");
        }
        return new ResolvedUrl(original, normalized, DEFAULT_COMPLETIONS_PATH, DEFAULT_EMBEDDINGS_PATH,
                false, false, "baseUrl 不含版本段：补默认 /v1 路径");
    }

    /**
     * 仅做基础归一（去空格、补 scheme、去末尾斜杠），供状态展示与探针复用。
     *
     * @param rawBaseUrl 原始配置
     * @return 归一后的地址
     */
    public String normalize(String rawBaseUrl) {
        if (rawBaseUrl == null || rawBaseUrl.isBlank()) {
            throw new IllegalArgumentException("ai.bridge.model.base-url 不能为空");
        }
        String value = rawBaseUrl.trim();
        String lower = value.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            value = "http://" + value;
        }
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    /**
     * 拼接完整请求地址（仅诊断/文档用，不参与真实请求构造）。
     *
     * @param resolved 归一结果
     * @return 形如 http://host:11434/v1/chat/completions
     */
    public String completionsUrl(ResolvedUrl resolved) {
        return resolved.baseUrl() + resolved.completionsPath();
    }

    private String stripSuffix(String value, int suffixLength) {
        String stripped = value.substring(0, value.length() - suffixLength);
        while (stripped.endsWith("/")) {
            stripped = stripped.substring(0, stripped.length() - 1);
        }
        return stripped;
    }

    /**
     * 解析结果。
     *
     * @param originalBaseUrl 原始配置
     * @param baseUrl         归一后的 baseUrl
     * @param completionsPath 非流式/流式对话路径
     * @param embeddingsPath  embedding 路径
     * @param compatApplied   是否触发了兼容归一（剥离了版本段）
     * @param v1Stripped      是否剥离了 /v1
     * @param note            诊断说明（启动日志/状态接口）
     */
    public record ResolvedUrl(String originalBaseUrl, String baseUrl, String completionsPath, String embeddingsPath,
                              boolean compatApplied, boolean v1Stripped, String note) {

        /** 最终请求地址（诊断展示）。 */
        public String completionsUrl() {
            return baseUrl + completionsPath;
        }
    }
}
