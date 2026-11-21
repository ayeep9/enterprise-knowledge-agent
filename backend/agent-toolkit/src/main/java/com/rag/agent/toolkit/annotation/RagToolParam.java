package com.rag.agent.toolkit.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * ============================================================================
 * 工具入参校验注解 @RagToolParam（P11）
 * ----------------------------------------------------------------------------
 * 与 LangChain4j 原生 {@code @P}（参数描述/是否必填）并存：{@code @P} 决定 JSON Schema，
 * 本注解决定切面的参数合法性校验规则。校验在工具方法执行前完成，失败抛
 * {@link com.rag.agent.toolkit.error.ToolExecutionException}（type=INVALID_ARGUMENT）。
 * ============================================================================
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.PARAMETER})
public @interface RagToolParam {

    /** 正则校验（空 = 不校验）；Java 正则语义，要求整体匹配。 */
    String pattern() default "";

    /** 数值下界（含）；仅对整数/浮点参数生效。 */
    long min() default Long.MIN_VALUE;

    /** 数值上界（含）；仅对整数/浮点参数生效。 */
    long max() default Long.MAX_VALUE;

    /** 字符串最大长度（&lt;=0 = 不限制）。 */
    int maxLength() default -1;

    /** 校验失败提示（空 = 自动生成）。 */
    String message() default "";
}
