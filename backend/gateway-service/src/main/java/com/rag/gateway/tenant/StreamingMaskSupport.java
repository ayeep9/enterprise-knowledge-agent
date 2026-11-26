package com.rag.gateway.tenant;

import com.rag.common.tenant.SensitiveMasker;
import com.rag.common.tenant.TenantContext;

/**
 * ============================================================================
 * 流式文本“边界安全”脱敏（P30）StreamingMaskSupport
 * ----------------------------------------------------------------------------
 * 为什么需要它：逐 token/chunk 直接跑正则会漏掩——手机号会被切成 "138"/"1234"/
 *   "5678"，每一段都不匹配 ^1[3-9]\d{9}$。做法是把“尾部可能是敏感信息前缀”的
 *   字符（数字、ASCII 字母、邮箱/卡号连接符）先扣留，等出现边界字符（空格、标点、
 *   中文）后，再把已确定安全的前缀整体掩码下发。
 *
 * 使用约定：一个流一个实例（非线程安全）；结束时必须调用 {@link #flush()}，
 *   否则扣留的尾巴会丢字。脱敏开关在构造时固化——SSE 的 delta 回调可能运行在
 *   Agent 线程池里，ThreadLocal 拿不到请求租户，必须由请求线程显式传进来。
 * ============================================================================
 */
public final class StreamingMaskSupport {

    /** 扣留缓冲上限：超过则强制整体掩码下发，避免无边界文本（超长数字串）无限积压。 */
    static final int MAX_PENDING = 64;

    /** 本流是否启用脱敏（构造时固化，避免跨线程丢 ThreadLocal）。 */
    private final boolean enabled;

    /** 尚未下发的尾部文本（可能是不完整敏感信息）。 */
    private final StringBuilder pending = new StringBuilder();

    /** 按当前线程租户上下文决定是否脱敏（在请求线程构造时使用）。 */
    public StreamingMaskSupport() {
        this(TenantContext.isDesensitizeEnabled());
    }

    /**
     * 显式指定脱敏开关。
     *
     * @param enabled true=脱敏；false=原样透传（按租户关闭）
     */
    public StreamingMaskSupport(boolean enabled) {
        this.enabled = enabled;
    }

    /** 本流是否启用脱敏。 */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 接收一段增量文本，返回可以安全下发的部分（可能为空串）。
     *
     * @param token 增量文本
     * @return 掩码后的可下发文本；无内容时返回空串
     */
    public String accept(String token) {
        if (token == null || token.isEmpty()) {
            return "";
        }
        if (!enabled) {
            // 关闭脱敏：扣留的内容也要原样吐出，保证语义连贯
            String rest = pending.toString();
            pending.setLength(0);
            return rest + token;
        }
        pending.append(token);
        int hold = holdTailLength(pending);
        int safe = pending.length() - hold;
        if (safe <= 0) {
            if (pending.length() > MAX_PENDING) {
                return drainAll();
            }
            return "";
        }
        String masked = SensitiveMasker.mask(pending.substring(0, safe));
        pending.delete(0, safe);
        return masked;
    }

    /**
     * 流结束：把扣留的尾巴掩码后吐出。
     *
     * @return 需要补发的尾部文本；无内容时返回空串
     */
    public String flush() {
        if (pending.length() == 0) {
            return "";
        }
        String masked = maskText(pending.toString());
        pending.setLength(0);
        return masked;
    }

    /**
     * 按本流开关掩码整段文本（done/step 等全文事件用）。
     *
     * @param text 原文
     * @return 掩码后文本；关闭脱敏时原样返回
     */
    public String maskText(String text) {
        if (text == null) {
            return null;
        }
        return enabled ? SensitiveMasker.mask(text) : text;
    }

    /** 是否还有未下发的扣留内容（用于判断是否需要补发）。 */
    public boolean hasPending() {
        return pending.length() > 0;
    }

    /** 强制把缓冲整体掩码吐出（超过 {@link #MAX_PENDING} 或无边界文本时）。 */
    private String drainAll() {
        String masked = maskText(pending.toString());
        pending.setLength(0);
        return masked;
    }

    /** 尾部连续“敏感信息字符”长度（这些字符不立即下发）。 */
    public static int holdTailLength(CharSequence text) {
        int i = text.length();
        while (i > 0 && isHoldChar(text.charAt(i - 1))) {
            i--;
        }
        return text.length() - i;
    }

    /** 数字 / ASCII 字母 / 邮箱与卡号常见连接符：可能是敏感信息的一段。 */
    private static boolean isHoldChar(char c) {
        return Character.isDigit(c) || (c < 128 && Character.isLetter(c))
                || c == '@' || c == '.' || c == '_' || c == '%' || c == '+' || c == '-';
    }
}
