package com.rag.agent.service.llm;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * TokenCounter 单元测试（确定性粗估规则）。
 */
class TokenCounterTest {

    @Test
    void cjkChars_eachCountsOne() {
        assertEquals(4, TokenCounter.estimate("你好世界"));
    }

    @Test
    void asciiWords_countedPerWord() {
        assertEquals(2, TokenCounter.estimate("hello world"));
    }

    @Test
    void mixedText_countsBoth() {
        // "你好" = 2；"rag" = 1；"知识库" = 3 → 6
        assertEquals(6, TokenCounter.estimate("你好 rag 知识库"));
    }

    @Test
    void nullOrEmpty_zero() {
        assertEquals(0, TokenCounter.estimate(null));
        assertEquals(0, TokenCounter.estimate(""));
    }

    @Test
    void estimateAll_sumsList() {
        // "你好"=2, "hello world"=2 → 合计 4
        assertEquals(4, TokenCounter.estimateAll(List.of("你好", "hello world")));
    }
}
