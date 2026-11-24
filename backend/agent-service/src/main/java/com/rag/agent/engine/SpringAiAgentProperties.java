package com.rag.agent.engine;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * SpringAI Alibaba 引擎参数 SpringAiAgentProperties（rag.agent.spring-ai.*）
 * ----------------------------------------------------------------------------
 * 说明：engine-mode / enabled / fallback-enabled 三个热开关由 AgentEngineSettings
 * 直接读 Environment（Nacos 刷新即时生效）；本类承载不需要热刷新的结构性参数。
 */
@Data
@Component
@ConfigurationProperties(prefix = "rag.agent.spring-ai")
public class SpringAiAgentProperties {

    /** 主线引擎总开关（与 rag.agent.spring-ai.enabled 同名，Settings 优先实时读取） */
    private boolean enabled = true;

    /** SpringAI 异常时自动回退自研引擎 */
    private boolean fallbackEnabled = true;

    /** 是否把非高危业务工具暴露给 ReActAgent（高危工具一律走审批，不暴露给模型） */
    private boolean toolsEnabled = true;

    /** 子代理摘要注入主上下文的最大字符数（上下文隔离：原始检索片段绝不进主上下文） */
    private int summaryMaxChars = 2000;

    /** 单次流式等待超时秒数（防 SSE 长连接悬挂） */
    private int streamTimeoutSeconds = 120;
}
