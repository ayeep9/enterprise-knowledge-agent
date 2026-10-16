package com.rag.agent.service.retrieve;

import com.rag.agent.config.RetrievalProperties;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * P3 项8：TokenizerConfig 按 rag.retrieval.tokenizer 配置选择生效分词器。
 */
class TokenizerConfigTest {

    private final TokenizerConfig config = new TokenizerConfig();

    /** 配置 hanlp → 选 HanlpTokenizer。 */
    @Test
    void selectsHanlp_whenConfigIsHanlp() {
        RetrievalProperties props = new RetrievalProperties();
        props.setTokenizer("hanlp");
        Tokenizer jieba = config.jiebaTokenizer();
        Tokenizer hanlp = config.hanlpTokenizer();
        Tokenizer chosen = config.tokenizer(jieba, hanlp, props);
        assertSame(hanlp, chosen);
        assertEquals("hanlp", chosen.name());
    }

    /** 缺省/空配置 → 默认 jieba（保持既有召回行为）。 */
    @Test
    void defaultsToJieba_whenUnset() {
        RetrievalProperties props = new RetrievalProperties();
        Tokenizer jieba = config.jiebaTokenizer();
        Tokenizer hanlp = config.hanlpTokenizer();
        assertSame(jieba, config.tokenizer(jieba, hanlp, props));
    }

    /** 未知配置 fail-safe 回退 jieba（演示行为）。 */
    @Test
    void unknownConfig_fallsBackToJieba() {
        RetrievalProperties props = new RetrievalProperties();
        props.setTokenizer("ik-analyzer");
        Tokenizer jieba = config.jiebaTokenizer();
        Tokenizer hanlp = config.hanlpTokenizer();
        assertSame(jieba, config.tokenizer(jieba, hanlp, props));
    }
}
