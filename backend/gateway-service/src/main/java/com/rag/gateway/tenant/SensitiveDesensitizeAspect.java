package com.rag.gateway.tenant;

import java.util.LinkedHashMap;
import java.util.Map;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

import com.rag.common.tenant.SensitiveMasker;

/**
 * 脱敏切面（P30）：注解 + 切面双模式，对返回值递归掩码；
 * 与 SSE/导出/日志共用 {@link SensitiveMasker} 同一套规则。
 */
@Aspect
@Component
public class SensitiveDesensitizeAspect {

    /**
     * 拦截 @Sensitive 方法/类。
     *
     * @param pjp 连接点
     * @return 脱敏后的返回值
     * @throws Throwable 原异常
     */
    @Around("@annotation(com.rag.gateway.tenant.Sensitive) || @within(com.rag.gateway.tenant.Sensitive)")
    public Object mask(ProceedingJoinPoint pjp) throws Throwable {
        Object result = pjp.proceed();
        if (result == null || !com.rag.common.tenant.TenantContext.isDesensitizeEnabled()) {
            return result;
        }
        if (result instanceof Map<?, ?> map) {
            Map<Object, Object> out = new LinkedHashMap<>();
            map.forEach((k, v) -> out.put(k, SensitiveMasker.maskObject(v)));
            return out;
        }
        // 统一响应包装：仅对 data 递归脱敏，保留 code/message（避免前端解析失败）
        if (result instanceof com.rag.common.ApiResponse<?> resp) {
            com.rag.common.ApiResponse<Object> out = new com.rag.common.ApiResponse<>();
            out.setCode(resp.getCode());
            out.setMessage(SensitiveMasker.maskIfEnabled(resp.getMessage()));
            out.setData(SensitiveMasker.maskObject(resp.getData()));
            return out;
        }
        return SensitiveMasker.maskObject(result);
    }
}