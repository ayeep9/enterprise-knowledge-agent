package com.rag.agent.service.retrieve;

import com.rag.agent.config.RetrievalProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.beans.factory.annotation.Qualifier;

/**
 * ============================================================================
 * 分词器装配 TokenizerConfig（P3 项8：按配置选择生效的 Tokenizer 实现）
 * ----------------------------------------------------------------------------
 * 装配策略：
 *   - 两个候选实现各自注册为独立 Bean（jiebaTokenizer / hanlpTokenizer），
 *     均非 @Primary，避免注入时歧义；
 *   - 本类再按 rag.retrieval.tokenizer（默认 jieba）挑出一个 @Primary Bean，
 *     Bm25Index / OverlapReranker 只依赖 Tokenizer 接口，对具体实现无感知。
 *
 * 演示代码（Demo）：配置即切换，重启生效；
 * 生产推荐写法（Prod）：
 *   - 切换分词器属于索引格式变更——BM25 内存索引缓存的 token 口径随之改变，
 *     切换后必须重建索引（重启 + 重传文档），否则查询 token 与索引 token 不匹配、召回归零；
 *   - 生产规模建议弃用内存 BM25，改 ES/OpenSearch（IK 分词插件），本类随之退役。
 */
@Slf4j
@Configuration
public class TokenizerConfig {

    /**
     * jieba 分词器 Bean（name=jieba，默认）。
     *
     * @return JiebaTokenizer 实例
     */
    @Bean
    public Tokenizer jiebaTokenizer() {
        return new JiebaTokenizer();
    }

    /**
     * HanLP 分词器 Bean（name=hanlp，候选）。
     *
     * @return HanlpTokenizer 实例
     */
    @Bean
    public Tokenizer hanlpTokenizer() {
        return new HanlpTokenizer();
    }

    /**
     * 按配置选择生效分词器（@Primary，供 Bm25Index / OverlapReranker 注入）。
     *
     * @param jieba  jieba 实现
     * @param hanlp  hanlp 实现
     * @param props 检索配置（rag.retrieval.tokenizer）
     * @return 生效分词器；配置非法时回退 jieba 并打 warn（fail-safe，保证启动不挂）
     */
    @Bean
    @Primary
    public Tokenizer tokenizer(@Qualifier("jiebaTokenizer") Tokenizer jieba,
                               @Qualifier("hanlpTokenizer") Tokenizer hanlp,
                               RetrievalProperties props) {
        String want = props.getTokenizer() == null ? "" : props.getTokenizer().trim();
        Tokenizer chosen;
        if ("hanlp".equalsIgnoreCase(want)) {
            chosen = hanlp;
        } else if ("jieba".equalsIgnoreCase(want) || want.isEmpty()) {
            chosen = jieba;
        } else {
            // 演示代码：未知配置 fail-safe 回退默认 jieba；生产应启动即失败（fail-fast）
            log.warn("[TokenizerConfig] 未知 rag.retrieval.tokenizer='{}'，回退默认 jieba", want);
            chosen = jieba;
        }
        log.info("[TokenizerConfig] 生效分词器 = {}", chosen.name());
        return chosen;
    }
}
