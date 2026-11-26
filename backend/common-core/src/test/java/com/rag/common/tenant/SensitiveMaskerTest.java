package com.rag.common.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 敏感信息脱敏单测（P30 门禁②）：手机号/身份证/邮箱/银行卡/自定义规则/开关/递归对象。
 */
class SensitiveMaskerTest {

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        SensitiveMasker.reloadCustom(List.of());
    }

    @Test
    @DisplayName("手机号保留前3后4")
    void masksPhone() {
        assertThat(SensitiveMasker.mask("联系人 13812345678 请回电"))
                .isEqualTo("联系人 138****5678 请回电");
    }

    @Test
    @DisplayName("18位身份证保留前6后4")
    void masksIdCard() {
        assertThat(SensitiveMasker.mask("110101199003071234"))
                .isEqualTo("110101********1234");
    }

    @Test
    @DisplayName("邮箱保留首字符与域名")
    void masksEmail() {
        assertThat(SensitiveMasker.mask("alice@example.com"))
                .isEqualTo("a***@example.com");
    }

    @Test
    @DisplayName("银行卡保留前4后4")
    void masksBankCard() {
        assertThat(SensitiveMasker.mask("6222021234567890123"))
                .isEqualTo("6222********0123");
    }

    @Test
    @DisplayName("无敏感信息与空串原样返回")
    void keepsPlainText() {
        assertThat(SensitiveMasker.mask("普通文本 abc-123")).isEqualTo("普通文本 abc-123");
        assertThat(SensitiveMasker.mask(null)).isNull();
        assertThat(SensitiveMasker.mask("")).isEmpty();
    }

    @Test
    @DisplayName("maskIfEnabled 受租户脱敏开关控制")
    void maskIfEnabledHonorsTenantSwitch() {
        TenantContext.set("tenant-b", true, false);
        assertThat(SensitiveMasker.maskIfEnabled("13812345678")).isEqualTo("13812345678");

        TenantContext.set("tenant-b", true, true);
        assertThat(SensitiveMasker.maskIfEnabled("13812345678")).isEqualTo("138****5678");
    }

    @Test
    @DisplayName("maskObject 递归 Map/List 且不修改原对象")
    void masksNestedObject() {
        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("phone", "13812345678");
        inner.put("count", 3);
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("items", List.of(inner));
        root.put("email", "bob@example.com");

        Object masked = SensitiveMasker.maskObject(root);

        assertThat(masked).isInstanceOf(Map.class);
        Map<?, ?> out = (Map<?, ?>) masked;
        assertThat(out.get("email")).isEqualTo("b***@example.com");
        Map<?, ?> maskedInner = (Map<?, ?>) ((List<?>) out.get("items")).get(0);
        assertThat(maskedInner.get("phone")).isEqualTo("138****5678");
        assertThat(maskedInner.get("count")).isEqualTo(3);
        // 原对象保持原文
        assertThat(inner.get("phone")).isEqualTo("13812345678");
    }

    @Test
    @DisplayName("自定义正则热刷新：整体替换、非法规则跳过、清空后失效")
    void reloadsCustomRules() {
        assertThat(SensitiveMasker.reloadCustom(List.of("EMP-\\d{4}", "(", "BAD-[0-9]+"))).isEqualTo(2);
        assertThat(SensitiveMasker.mask("工号 EMP-1234 与 BAD-9")).isEqualTo("工号 *** 与 ***");

        assertThat(SensitiveMasker.reloadCustom(List.of())).isZero();
        assertThat(SensitiveMasker.mask("工号 EMP-1234")).isEqualTo("工号 EMP-1234");
    }
}
