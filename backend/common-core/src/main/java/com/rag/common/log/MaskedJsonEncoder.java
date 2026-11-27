package com.rag.common.log;

import ch.qos.logback.classic.encoder.JsonEncoder;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.rag.common.tenant.SensitiveMasker;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;

/**
 * ============================================================================
 * P32 容器 JSON 日志编码器 MaskedJsonEncoder
 * ----------------------------------------------------------------------------
 * 继承 Logback 原生 JsonEncoder（无额外依赖），对 formattedMessage/message 先走
 * P30 SensitiveMasker.maskIfEnabled 再序列化，保证 JSON 日志与文本日志脱敏一致。
 * MDC（traceId/tenant_id/engine-mode/model-id 等）由 JsonEncoder 的 mdc 字段输出。
 * ============================================================================
 */
public class MaskedJsonEncoder extends JsonEncoder {

    @Override
    public byte[] encode(ILoggingEvent event) {
        return super.encode(masked(event));
    }

    private static ILoggingEvent masked(ILoggingEvent event) {
        if (event == null) {
            return null;
        }
        return (ILoggingEvent) Proxy.newProxyInstance(
                MaskedJsonEncoder.class.getClassLoader(),
                new Class<?>[]{ILoggingEvent.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getFormattedMessage".equals(name)) {
                        return SensitiveMasker.maskIfEnabled(event.getFormattedMessage());
                    }
                    if ("getMessage".equals(name)) {
                        return SensitiveMasker.maskIfEnabled(event.getMessage());
                    }
                    try {
                        return method.invoke(event, args);
                    } catch (InvocationTargetException ex) {
                        throw ex.getTargetException();
                    }
                });
    }
}
