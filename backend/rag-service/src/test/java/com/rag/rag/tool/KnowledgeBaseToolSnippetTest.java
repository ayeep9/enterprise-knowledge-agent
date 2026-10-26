package com.rag.rag.tool;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P8 门禁⑤：片段摘要窗口单测。
 * 回归场景：片段中部才是证据（如「第三章 请假流程」在第 370 字附近），
 * 固定前缀截断会让模型误答「暂未找到相关资料」。
 */
class KnowledgeBaseToolSnippetTest {

    /** 构造 500 字片段，请假流程位于第 370 字附近（模拟员工手册 chunk0） */
    private String handbook() {
        StringBuilder sb = new StringBuilder();
        sb.append("员工手册（V2.1）\n\n第一章 总则\n本手册适用于公司全体正式员工。\n\n");
        sb.append("第二章 考勤制度\n1. 标准工作时间为每日 9:00-18:00。\n".repeat(6));
        sb.append("第三章 请假流程\n员工请假统一走 OA 系统，完整流程共三步：提交申请、直属主管审批、HR 备案。\n");
        return sb.toString();
    }

    @Test
    void snippet_centersOnQueryKeyword() {
        String out = KnowledgeBaseTool.snippet(handbook(), "请假的流程是什么？");

        assertTrue(out.contains("请假流程"), "摘要必须包含片段中部的证据，实际=" + out);
        assertTrue(out.length() <= KnowledgeBaseTool.SNIPPET_LEN + 2, "摘要长度应受控，实际=" + out.length());
    }

    @Test
    void snippet_shortContentKeptAsIs() {
        assertEquals("短内容", KnowledgeBaseTool.snippet("短内容", "请假"));
    }

    @Test
    void snippet_noKeywordFallsBackToPrefix() {
        String out = KnowledgeBaseTool.snippet(handbook(), "完全无关的查询语句");
        assertTrue(out.startsWith("员工手册"), "未命中关键词时回退前缀窗口，实际=" + out);
    }

    @Test
    void snippet_nullOrEmpty() {
        assertEquals("", KnowledgeBaseTool.snippet(null, "请假"));
        assertEquals("", KnowledgeBaseTool.snippet("", "请假"));
    }
}
