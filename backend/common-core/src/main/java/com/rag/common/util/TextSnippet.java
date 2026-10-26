package com.rag.common.util;

/**
 * ============================================================================
 * 片段摘要窗口工具 TextSnippet（P8）
 * ----------------------------------------------------------------------------
 * 背景：知识库片段常把关键证据放在正文中部（如员工手册「第三章 请假流程」在
 * 第 370 字附近）。若固定截取前缀（原实现 120/300 字），证据无法进入模型上下文，
 * 表现为「召回命中但答暂未找到」。
 *
 * 策略：优先以 query 关键词首次命中位置为锚点开窗（前留少量上下文），
 * 未命中则回退前缀窗口；窗口两端补省略号，长度受 maxLen 约束。
 * ============================================================================
 */
public final class TextSnippet {

    /** 窗口内关键词前保留的上下文长度 */
    private static final int LEAD = 30;

    /** 关键词滑动匹配最大长度（中文 2~6 字） */
    private static final int MAX_KEY_LEN = 6;

    private TextSnippet() {
    }

    /**
     * 生成片段摘要窗口。
     *
     * @param content 片段全文（可为 null）
     * @param query   检索语句（可为 null/空）
     * @param maxLen  窗口最大字符数
     * @return 摘要；内容短于窗口时原样返回
     */
    public static String window(String content, String query, int maxLen) {
        if (content == null || content.isEmpty() || maxLen <= 0) {
            return content == null ? "" : content;
        }
        if (content.length() <= maxLen) {
            return content;
        }
        int pos = hitPosition(content, query);
        int start = pos < 0 ? 0 : Math.max(0, pos - LEAD);
        if (start + maxLen > content.length()) {
            start = Math.max(0, content.length() - maxLen);
        }
        String body = content.substring(start, start + maxLen);
        boolean prefix = start > 0;
        boolean suffix = start + maxLen < content.length();
        return (prefix ? "…" : "") + body + (suffix ? "…" : "");
    }

    /**
     * 在内容中定位 query 关键词的最早命中位置（由长到短滑窗匹配，优先长词）。
     *
     * @param content 片段全文
     * @param query   检索语句
     * @return 命中下标；未命中返回 -1
     */
    public static int hitPosition(String content, String query) {
        if (content == null || content.isEmpty() || query == null || query.isBlank()) {
            return -1;
        }
        int maxLen = Math.min(MAX_KEY_LEN, query.length());
        for (int len = maxLen; len >= 2; len--) {
            int best = -1;
            for (int i = 0; i + len <= query.length(); i++) {
                String token = query.substring(i, i + len).trim();
                if (token.length() < 2) {
                    continue;
                }
                int idx = content.indexOf(token);
                if (idx >= 0 && (best < 0 || idx < best)) {
                    best = idx;
                }
            }
            if (best >= 0) {
                return best;
            }
        }
        return -1;
    }
}
