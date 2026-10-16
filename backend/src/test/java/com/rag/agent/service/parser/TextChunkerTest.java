package com.rag.agent.service.parser;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TextChunker 单元测试（纯本地、无外部依赖）。
 * 覆盖：中文切片长度、重叠、短文本边界、空输入。
 */
class TextChunkerTest {

    /** 构造 500/50 的分片器。 */
    private TextChunker chunker(int size, int overlap) {
        return new TextChunker(size, overlap);
    }

    @Test
    void shortText_returnsSingleChunk() {
        List<String> chunks = chunker(500, 50).chunk("这是一段短文本。");
        assertEquals(1, chunks.size());
        assertEquals("这是一段短文本。", chunks.get(0));
    }

    @Test
    void blankText_returnsEmpty() {
        assertTrue(chunker(500, 50).chunk(null).isEmpty());
        assertTrue(chunker(500, 50).chunk("   \n  ").isEmpty());
    }

    @Test
    void chineseText_splitsBySizeAndOverlap() {
        // 250 个汉字，窗口 100，重叠 20，步长 80
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 250; i++) {
            sb.append('测');
        }
        TextChunker c = chunker(100, 20);
        List<String> chunks = c.chunk(sb.toString());
        // 首片 100 字；后续每片长度 <= 100
        assertEquals(100, chunks.get(0).length());
        for (String s : chunks) {
            assertTrue(s.length() <= 100, "单片不得超过窗口大小");
        }
        // 步长 80：起点 0,80,160；第三片 end=250=n 直接结束 → 3 片
        assertEquals(3, chunks.size());
        // 末片为 160..250，共 90 字
        String last = chunks.get(chunks.size() - 1);
        assertEquals(90, last.length());
    }

    @Test
    void overlapKeepsAdjacentContext() {
        // 窗口 10，重叠 3，文本 15 字 → 片1: 0-10, 片2: 7-15(8字)
        String text = "0123456789abcdefghij"; // 20 个字符
        TextChunker c = chunker(10, 3);
        List<String> chunks = c.chunk(text);
        assertEquals("0123456789", chunks.get(0));
        // 第二片起点 7："789abcdefg"（重叠位置 789 与上一片尾部重合）
        assertEquals("789abcdefg", chunks.get(1));
    }

    @Test
    void overlapGreaterThanSize_throws() {
        try {
            chunker(100, 100);
            org.junit.jupiter.api.Assertions.fail("应抛出异常");
        } catch (IllegalArgumentException ignored) {
            // 预期
        }
    }
}
