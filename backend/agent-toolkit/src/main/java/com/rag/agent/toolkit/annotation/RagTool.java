package com.rag.agent.toolkit.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * ============================================================================
 * RAG 工具扩展注解 @RagTool（P11）
 * ----------------------------------------------------------------------------
 * 与 LangChain4j 原生 {@link dev.langchain4j.agent.tool.Tool @Tool} 配合使用：
 *   - {@code @Tool} 负责「能力声明 + 描述 + 参数 Schema」的标准契约（原生 function call 解析不动）；
 *   - {@code @RagTool} 只承载注册中心扩展元信息：启用状态、权限标识、限流 key、脱敏字段。
 *
 * 用法（两个注解同时标注在同一个 public 方法上）：
 * <pre>
 * &#64;Tool("查询文档元信息")
 * &#64;RagTool(permission = "doc:read", rateLimitPerMinute = 30, redactFields = {"ownerId"})
 * public String queryDocument(&#64;P("文档 ID") Long docId) { ... }
 * </pre>
 *
 * 未标注 {@code @RagTool} 的 {@code @Tool} 方法同样会被注册，扩展元信息取默认值
 * （无权限要求、无限流覆盖、无额外脱敏字段）。
 * ============================================================================
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface RagTool {

    /** 工具名覆盖（空 = 使用 @Tool 声明名，再空则使用方法名）。 */
    String name() default "";

    /** 工具描述覆盖（空 = 使用 @Tool 的 value）。 */
    String description() default "";

    /** 注解级启停（false = 编译期硬关停，Nacos 无法再打开；默认 true）。 */
    boolean enabled() default true;

    /**
     * 逻辑权限标识（空 = 不校验）。
     * 现有实现支持 {@code doc:read}：按 doc_permission 表 + owner 判定当前登录用户
     * 是否可见入参中的 docId；未知权限标识按失败关闭（拒绝）处理。
     */
    String permission() default "";

    /** 限流 key（空 = 工具名）；同一 key 共享计数窗口。 */
    String rateLimitKey() default "";

    /** 单用户每分钟限流阈值（&lt;=0 = 使用全局默认值 ai.agent.toolkit.rate-limit.default-per-minute）。 */
    int rateLimitPerMinute() default -1;

    /** 允许调用该工具的用户白名单（空 = 不限制；非空则必须命中）。 */
    String[] allowedUsers() default {};

    /** 额外脱敏字段名（大小写不敏感的入参名，命中后日志仅保留掩码）。 */
    String[] redactFields() default {};
}
