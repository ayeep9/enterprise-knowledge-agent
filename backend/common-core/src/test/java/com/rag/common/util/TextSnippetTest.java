package com.rag.common.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P8 门禁⑤：摘要窗口工具单测（证据位于片段中部时不得丢失）。
 */
class TextSnippetTest {

    /** 500 字片段：请假流程位于第 272 字附近（模拟员工手册 chunk0） */
    private String handbook() {
        StringBuilder sb = new StringBuilder();
        sb.append("员工手册（V2.1）\n\n第一章 总则\n本手册适用于公司全体正式员工。\n\n");
        sb.append("第二章 考勤制度\n1. 标准工作时间为每日 9:00-18:00。\n".repeat(8));
        sb.append("第三章 请假流程\n员工请假统一走 OA 系统，完整流程共三步：提交申请、主管审批、HR 备案。\n");
        return sb.toString();
    }

    @Test
    void window_centersOnKeyword() {
        String out = TextSnippet.window(handbook(), "请假的流程是什么？", 240);
        assertTrue(out.contains("请假流程"), "窗口必须覆盖中部证据，实际=" + out);
        assertTrue(out.length() <= 242, "窗口长度受控，实际=" + out.length());
    }

    @Test
    void window_shortContentUnchanged() {
        assertEquals("短内容", TextSnippet.window("短内容", "请假", 240));
    }

    @Test
    void window_noKeywordUsesPrefix() {
        String out = TextSnippet.window(handbook(), "完全无关的查询", 100);
        assertTrue(out.startsWith("员工手册"), "未命中关键词回退前缀，实际=" + out);
        assertTrue(out.endsWith("…"), "截断应补省略号");
    }

    @Test
    void hitPosition_prefersLongestToken() {
        String content = "前文…第三章 请假流程 员工请假统一走 OA 系统";
        int pos = TextSnippet.hitPosition(content, "请假流程怎么走");
        assertEquals(content.indexOf("请假流程"), pos, "应命中最长关键词而非最短词");
    }

    @Test
    void window_nullSafe() {
        assertEquals("", TextSnippet.window(null, "请假", 10));
    }
}
