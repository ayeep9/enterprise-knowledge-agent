package com.rag.kb.recycle.aspect;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * ============================================================================
 * 文档级权限注解 @RequireKbDocOwner（P18）
 * ----------------------------------------------------------------------------
 * 标注在「按 docId 操作文档」的方法上：切面按参数名取出 docId / kbId / userId，
 * 校验文档 owner 或 ADMIN，并拦截跨知识库空间操作（复用 KbSpaceGuard 的空间归属规则）。
 * ============================================================================
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface RequireKbDocOwner {

    /** docId 参数名。 */
    String docId() default "docId";

    /** kbId 参数名（可空：为空时按文档自身 kbId 校验）。 */
    String kbId() default "kbId";

    /** 操作人参数名。 */
    String userId() default "userId";
}
