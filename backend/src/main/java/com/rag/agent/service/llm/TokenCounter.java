package com.rag.agent.service.llm;

import java.util.List;

/**
 * ============================================================================
 * Token 计数器 TokenCounter（演示版粗估）
 * ----------------------------------------------------------------------------
 * 规则（确定性、无三方分词依赖，便于单测）：
 *   - 每个中日韩汉字 ≈ 1 token；
 *   - 连续的非 CJK 空白分隔串按词计，每词 ≈ 1 token；
 * 演示代码（Demo）：粗估即可，仅用于 chat_messages.token_count 演示展示；
 * 生产推荐写法（Prod）：接入模型对应 tokenizer（如 qwen 的 tiktoken 扩展）精确计数。
 */
public final class TokenCounter {

    /** 工具类禁止实例化 */
    private TokenCounter() {
    }

    /**
     * 估算文本 token 数。
     *
     * @param text 文本（可空）
     * @return 估算 token 数（>=0）
     */
    public static int estimate(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int tokens = 0;
        StringBuilder asciiWord = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (isCjk(c)) {
                // 先把已累积的英文单词结算
                if (asciiWord.length() > 0) {
                    tokens += 1;
                    asciiWord.setLength(0);
                }
                tokens += 1;
            } else if (Character.isWhitespace(c) || isPunct(c)) {
                if (asciiWord.length() > 0) {
                    tokens += 1;
                    asciiWord.setLength(0);
                }
            } else {
                asciiWord.append(c);
            }
        }
        if (asciiWord.length() > 0) {
            tokens += 1;
        }
        return tokens;
    }

    /**
     * 判断是否 CJK 统一表意文字。
     *
     * @param c 字符
     * @return 是否 CJK
     */
    private static boolean isCjk(char c) {
        return c >= 0x4E00 && c <= 0x9FFF;
    }

    /**
     * 判断是否常见标点（用于英文单词切分）。
     *
     * @param c 字符
     * @return 是否标点
     */
    private static boolean isPunct(char c) {
        return !Character.isLetterOrDigit(c);
    }

    /**
     * 批量估算（便捷方法）。
     *
     * @param texts 文本列表
     * @return token 合计
     */
    public static int estimateAll(List<String> texts) {
        if (texts == null) {
            return 0;
        }
        int sum = 0;
        for (String t : texts) {
            sum += estimate(t);
        }
        return sum;
    }
}
