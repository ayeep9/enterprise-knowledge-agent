package com.rag.agent.service.retrieve;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PermissionFilter 单元测试（Milvus 过滤表达式生成 / 空集合语义）。
 */
class PermissionFilterTest {

    @Test
    void buildExpression_normalSet() {
        String expr = PermissionFilter.buildFilterExpression(List.of(3L, 1L, 2L));
        // 排序后稳定输出
        assertEquals("doc_id in [1,2,3]", expr);
    }

    @Test
    void buildExpression_singleId() {
        assertEquals("doc_id in [42]", PermissionFilter.buildFilterExpression(List.of(42L)));
    }

    @Test
    void emptySet_returnsEmptyString() {
        assertFalse(PermissionFilter.hasAnyVisibleDoc(List.of()));
        assertEquals("", PermissionFilter.buildFilterExpression(List.of()));
    }

    @Test
    void nullSet_returnsEmptyString() {
        assertFalse(PermissionFilter.hasAnyVisibleDoc(null));
        assertEquals("", PermissionFilter.buildFilterExpression(null));
    }

    @Test
    void nonEmptySet_hasPermission() {
        assertTrue(PermissionFilter.hasAnyVisibleDoc(List.of(1L)));
    }
}
