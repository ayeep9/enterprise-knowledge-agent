package com.rag.gateway.nacos;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ============================================================================
 * P30 / F3：配置差异单测
 * ----------------------------------------------------------------------------
 * 验证 YAML 压平后的键级差异、非法 YAML 退化为 ALL、空配置按整份变更处理。
 * ============================================================================
 */
class ConfigChangeDifferTest {

    @Test
    void reportsChangedLeafKeys() {
        assertThat(ConfigChangeDiffer.changedKeys("a: 1\nb: 2", "a: 1\nb: 3")).isEqualTo("b");
    }

    @Test
    void flattensNestedKeysWithDotPath() {
        assertThat(ConfigChangeDiffer.changedKeys("x:\n  y: 1\n  z: 2", "x:\n  y: 1\n  z: 9"))
                .isEqualTo("x.z");
    }

    @Test
    void treatsAddedKeyAsChange() {
        assertThat(ConfigChangeDiffer.changedKeys("a: 1", "a: 1\nb: 2")).isEqualTo("b");
    }

    @Test
    void returnsAllWhenYamlUnparseable() {
        assertThat(ConfigChangeDiffer.changedKeys("a: [1, 2", "a: 1")).isEqualTo("ALL");
    }

    @Test
    void emptyConfigComparesAsWholeDocument() {
        assertThat(ConfigChangeDiffer.changedKeys("", "a: 1")).isEqualTo("a");
        assertThat(ConfigChangeDiffer.changedKeys("a: 1", "")).isEqualTo("a");
    }
}
