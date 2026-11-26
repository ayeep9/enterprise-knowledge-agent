package com.rag.common.tenant;

import ch.qos.logback.classic.pattern.MessageConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;

/**
 * 日志脱敏转换器（P30）：logback 的 %maskedMsg 转换词，按当前租户开关屏蔽手机号/身份证/邮箱/银行卡。
 *
 * <p>只在格式化后的消息上做正则替换，不改变日志级别、时间、MDC 等其他字段；
 * 无租户上下文（启动、定时任务）时按默认租户策略处理。</p>
 */
public class MaskingMessageConverter extends MessageConverter {

    @Override
    public String convert(ILoggingEvent event) {
        String formatted = event.getFormattedMessage();
        return SensitiveMasker.maskIfEnabled(formatted);
    }
}
