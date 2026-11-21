package com.rag.agent.toolkit.invoke;

import com.rag.agent.toolkit.config.ToolProperties;
import com.rag.agent.toolkit.registry.ToolDescriptor;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ============================================================================
 * 入参/出参脱敏与摘要 ToolRedactor（P11）
 * ----------------------------------------------------------------------------
 * 双保险脱敏（只作用于「日志与埋点」，返回给模型的值永远是原值，门禁③）：
 *   1. 字段名命中敏感词（password/token/secret/apikey/authorization/idcard…）
 *      或注解 {@code redactFields} / Nacos 配置的脱敏字段 → 整值替换为 ***；
 *   2. 文本内容按正则掩码：手机号 138****1234、18 位身份证 110101********1234、
 *      {@code token=xxx} 形式的键值对 → token=***。
 * 最后按 ai.agent.toolkit.log.max-chars 截断（默认 120 字符）。
 * ============================================================================
 */
public class ToolRedactor {

    /** 手机号（保留前 3 后 4）。 */
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)(1[3-9]\\d)(\\d{4})(\\d{4})(?!\\d)");

    /** 18 位身份证（保留前 6 后 4）。 */
    private static final Pattern ID_CARD =
            Pattern.compile("(?<![0-9A-Za-z])(\\d{6})(\\d{8})(\\d{3}[0-9Xx])(?![0-9A-Za-z])");

    /** key=value / key: value 形式的密钥。 */
    private static final Pattern SECRET_ASSIGN = Pattern.compile(
            "(?i)(password|passwd|pwd|secret|token|access[_-]?token|apikey|api[_-]?key|authorization)"
                    + "\\s*[=:]\\s*([^\\s,;]+)");

    /** 内置敏感字段名（小写）。 */
    private static final Set<String> SENSITIVE_NAMES = Set.of(
            "password", "passwd", "pwd", "secret", "token", "accesstoken", "access_token",
            "refreshtoken", "apikey", "api_key", "api-key", "authorization", "credential",
            "credentials", "privatekey", "private_key", "idcard", "id_card", "bankcard", "cardno");

    private final ToolProperties properties;

    /**
     * 构造脱敏器。
     *
     * @param properties 配置（读取摘要长度）
     */
    public ToolRedactor(ToolProperties properties) {
        this.properties = properties;
    }

    /**
     * 生成入参摘要（脱敏 + 截断）。
     *
     * @param descriptor 工具
     * @param args       入参
     * @return 可安全落日志的摘要
     */
    public String summarizeArgs(ToolDescriptor descriptor, Map<String, Object> args) {
        if (args == null || args.isEmpty()) {
            return "{}";
        }
        Set<String> extra = new LinkedHashSet<>();
        extra.addAll(descriptor.redactFields());
        extra.addAll(properties.redactFields(descriptor.name()));
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, Object> e : args.entrySet()) {
            String key = e.getKey();
            Object value = e.getValue();
            String rendered = isSensitiveName(key, extra) ? "***" : render(value);
            parts.add(key + "=" + rendered);
        }
        return truncate(mask(String.join(", ", parts)));
    }

    /**
     * 生成出参摘要（脱敏 + 截断）。
     *
     * @param value 工具返回值
     * @return 可安全落日志的摘要
     */
    public String summarizeResult(Object value) {
        return truncate(mask(render(value)));
    }

    /**
     * 文本脱敏（手机号/身份证/密钥键值对）。
     *
     * @param text 原始文本
     * @return 脱敏文本
     */
    public String mask(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String out = PHONE.matcher(text).replaceAll("$1****$3");
        out = ID_CARD.matcher(out).replaceAll("$1********$3");
        Matcher m = SECRET_ASSIGN.matcher(out);
        out = m.replaceAll("$1=***");
        return out;
    }

    /**
     * 是否为敏感字段名。
     *
     * @param key   字段名
     * @param extra 额外脱敏字段（注解 + Nacos）
     * @return true = 整值掩码
     */
    public boolean isSensitiveName(String key, Set<String> extra) {
        if (key == null) {
            return false;
        }
        String lower = key.toLowerCase(Locale.ROOT);
        if (SENSITIVE_NAMES.contains(lower)) {
            return true;
        }
        for (String name : extra) {
            if (name != null && name.equalsIgnoreCase(lower)) {
                return true;
            }
        }
        return lower.contains("password") || lower.contains("secret") || lower.contains("token")
                || lower.contains("apikey") || lower.contains("authorization")
                || lower.contains("credential") || lower.contains("privatekey");
    }

    /**
     * 对象转文本（集合/Map 走 toString，避免额外序列化依赖）。
     *
     * @param value 值
     * @return 文本
     */
    private String render(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof CharSequence cs) {
            return cs.toString();
        }
        return String.valueOf(value);
    }

    /**
     * 按配置截断。
     *
     * @param text 文本
     * @return 截断文本
     */
    private String truncate(String text) {
        int max = properties.getLog().getMaxChars();
        if (max <= 0 || text == null || text.length() <= max) {
            return text;
        }
        return text.substring(0, max) + "…";
    }
}
