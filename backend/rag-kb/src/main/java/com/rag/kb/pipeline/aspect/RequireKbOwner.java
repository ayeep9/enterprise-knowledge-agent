package com.rag.kb.pipeline.aspect;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * ============================================================================
 * 知识库归属校验注解 @RequireKbOwner（P17）
 * ----------------------------------------------------------------------------
 * 标注在导入服务方法上，value 指定参数名：
 *   - "kbId"   → 直接以该参数校验空间归属（空值视为个人默认空间 kb-{user}）；
 *   - "taskId" → 先加载任务再以其 kbId 校验（死信重推场景）。
 * 切面在方法执行前拦截，越权抛 KbAccessDeniedException（HTTP 403）并写审计。
 * ============================================================================
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface RequireKbOwner {

    /** 承载 kbId 或 taskId 的参数名。 */
    String value() default "kbId";
}
