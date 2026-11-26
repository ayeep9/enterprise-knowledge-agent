package com.rag.common.tenant;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

/**
 * 全局敏感信息脱敏器（P30）：手机号、身份证、邮箱、银行卡 + 自定义正则。
 *
 * <p>纯函数、无 Spring 依赖，日志/SSE/导出/审计共用同一套规则，避免多份正则漂移。</p>
 */
public final class SensitiveMasker {

    /** 手机号：保留前 3 后 4。 */
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)(1[3-9]\\d{9})(?!\\d)");

    /** 身份证：18 位，保留前 6 后 4。 */
    private static final Pattern ID_CARD = Pattern.compile("(?<!\\d)([1-9]\\d{5})(\\d{8})(\\d{3}[0-9Xx])(?!\\d)");

    /** 邮箱：保留首字符与域名。 */
    private static final Pattern EMAIL = Pattern.compile("([A-Za-z0-9._%+-]{1,64})@([A-Za-z0-9.-]+\\.[A-Za-z]{2,})");

    /** 银行卡：16–19 位，保留前 4 后 4。 */
    private static final Pattern BANK_CARD = Pattern.compile("(?<!\\d)(\\d{4})\\d{8,11}(\\d{4})(?!\\d)");

    /** 自定义规则（支持 Nacos 热刷新，读写线程安全）。 */
    private static final List<Pattern> CUSTOM = new CopyOnWriteArrayList<>();

    private SensitiveMasker() {
    }

    /**
     * 注册自定义脱敏正则（分组 1 保留，分组 2 可选保留尾部；否则整体替换为 ***）。
     *
     * @param regex 正则
     */
    public static synchronized void registerCustom(String regex) {
        if (regex != null && !regex.isBlank()) {
            CUSTOM.add(Pattern.compile(regex));
        }
    }

    /**
     * 整体替换自定义脱敏正则（Nacos 热刷新调用），非法正则跳过。
     *
     * @param regexes 正则列表
     * @return 实际生效的规则数
     */
    public static synchronized int reloadCustom(List<String> regexes) {
        CUSTOM.clear();
        if (regexes != null) {
            for (String regex : regexes) {
                if (regex == null || regex.isBlank()) {
                    continue;
                }
                try {
                    CUSTOM.add(Pattern.compile(regex));
                } catch (RuntimeException ignored) {
                    // 单条规则非法不影响其余规则
                }
            }
        }
        return CUSTOM.size();
    }

    /**
     * 当前生效的自定义规则数。
     *
     * @return 规则数
     */
    public static int customRuleCount() {
        return CUSTOM.size();
    }

    /**
     * 按当前租户开关脱敏。
     *
     * @param text 原文
     * @return 掩码文本
     */
    public static String maskIfEnabled(String text) {
        return TenantContext.isDesensitizeEnabled() ? mask(text) : text;
    }

    /**
     * 强制脱敏。
     *
     * @param text 原文
     * @return 掩码文本
     */
    public static String mask(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String out = replacePhone(text);
        out = replaceIdCard(out);
        out = replaceEmail(out);
        out = replaceBankCard(out);
        for (Pattern p : CUSTOM) {
            out = p.matcher(out).replaceAll("***");
        }
        return out;
    }

    private static String replacePhone(String text) {
        var m = PHONE.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String v = m.group(1);
            m.appendReplacement(sb, v.substring(0, 3) + "****" + v.substring(7));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String replaceIdCard(String text) {
        var m = ID_CARD.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, m.group(1) + "********" + m.group(3));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String replaceEmail(String text) {
        var m = EMAIL.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String local = m.group(1);
            m.appendReplacement(sb, local.charAt(0) + "***@" + m.group(2));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String replaceBankCard(String text) {
        var m = BANK_CARD.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, m.group(1) + "********" + m.group(2));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * 递归脱敏 Map/List/String（SSE data、审计导出复用）。
     *
     * @param value 任意值
     * @return 脱敏后的副本
     */
    public static Object maskObject(Object value) {
        if (value instanceof String s) {
            return maskIfEnabled(s);
        }
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> out = new LinkedHashMap<>();
            map.forEach((k, v) -> out.put(k, maskObject(v)));
            return out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(maskObject(item));
            }
            return out;
        }
        return value;
    }
}