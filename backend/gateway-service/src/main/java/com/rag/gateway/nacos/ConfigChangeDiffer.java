package com.rag.gateway.nacos;

import org.yaml.snakeyaml.Yaml;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * ============================================================================
 * P30 配置文本差异（审计用）
 * ----------------------------------------------------------------------------
 * 把 YAML 压平成 path→value，比较前后两份配置的键集合与值，产出变更键列表。
 * 非 YAML / 解析失败时退化为“整体变更”，不抛异常（审计不能阻断配置生效）。
 * ============================================================================
 */
final class ConfigChangeDiffer {

    private static final int MAX_KEYS = 50;

    private ConfigChangeDiffer() {
    }

    /**
     * 计算变更键。
     *
     * @param oldValue 旧配置全文
     * @param newValue 新配置全文
     * @return 逗号分隔的变更键；解析失败返回 "ALL"
     */
    static String changedKeys(String oldValue, String newValue) {
        Map<String, String> before = flatten(oldValue);
        Map<String, String> after = flatten(newValue);
        if (before == null || after == null) {
            return "ALL";
        }
        Set<String> keys = new TreeSet<>();
        keys.addAll(before.keySet());
        keys.addAll(after.keySet());
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (String key : keys) {
            if (!Objects.equals(before.get(key), after.get(key))) {
                if (count > 0) {
                    sb.append(", ");
                }
                sb.append(key);
                if (++count >= MAX_KEYS) {
                    sb.append(" …");
                    break;
                }
            }
        }
        return sb.length() == 0 ? "" : sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> flatten(String yaml) {
        if (yaml == null || yaml.isBlank()) {
            return Map.of();
        }
        try {
            Object loaded = new Yaml().load(yaml);
            if (!(loaded instanceof Map<?, ?> map)) {
                return null;
            }
            Map<String, String> flat = new LinkedHashMap<>();
            walk("", (Map<String, Object>) map, flat);
            return flat;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static void walk(String prefix, Map<String, Object> node, Map<String, String> flat) {
        node.forEach((key, value) -> {
            String path = prefix.isEmpty() ? key : prefix + "." + key;
            if (value instanceof Map<?, ?> child) {
                walk(path, (Map<String, Object>) child, flat);
            } else {
                flat.put(path, String.valueOf(value));
            }
        });
    }
}
