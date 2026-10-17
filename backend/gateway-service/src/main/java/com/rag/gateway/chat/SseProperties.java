package com.rag.gateway.chat;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * P5-A SSE 流式配置（sse.*）
 * ----------------------------------------------------------------------------
 * mode=local：gateway 单体直接跑原 SSE 逻辑（调 chatService.chat 后回放，与 P4 一致）。
 * mode=remote：gateway 经 WebClient 流式调 agent /internal/chat/stream，持续透传事件。
 * 默认 local（回滚保险）；remote 才启用跨进程流式通道。
 *
 * 超时/最大连接数可被 Nacos 配置（{service}-{profile}.yaml 追加 sse.*）覆盖，本地 yml 兜底。
 */
@Data
@Component
@ConfigurationProperties(prefix = "sse")
public class SseProperties {

    /** 流式模式：local | remote（默认 local） */
    private String mode = "local";

    /** SSE 长连接超时（毫秒），超时自动 complete 释放 */
    private long timeoutMs = 120_000L;

    /** gateway 最大并发 SSE 连接数（超过拒绝，防资源耗尽） */
    private int maxConnections = 64;

    /** agent 内部流式接口基址（remote 模式；直连 18081，内部端口不对外） */
    private String agentBaseUrl = "http://localhost:18081";

    /** 内部鉴权 token（与 InternalAuthFilter 一致） */
    private String internalToken = "rag-internal-2026";
}
