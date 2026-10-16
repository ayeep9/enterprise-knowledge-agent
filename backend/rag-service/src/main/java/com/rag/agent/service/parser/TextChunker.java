package com.rag.agent.service.parser;

import com.rag.agent.config.AgentProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 * 文本分片器 TextChunker（契约 §4：按字符 500 / 重叠 50）
 * ----------------------------------------------------------------------------
 * 职责：
 *   把解析后的纯文本按「字符数」切成固定窗口片段，相邻窗口重叠 overlap 字符，
 *   保证跨片段语义不被硬切断。
 *
 * 演示代码（Demo）：
 *   - 纯按字符切片，不感知句子/段落边界；空白行仅做 trim；
 * 生产推荐写法（Prod）：
 *   - 按中文句号/段落边界切分（RecursiveCharacterTextSplitter 思路），
 *   - 片段带层级元数据（章节路径），超长片段二次切分，过短片段向上合并。
 */
@Slf4j
@Component
public class TextChunker implements ChunkStrategy {

    /** 分片目标字符数 */
    private final int chunkSize;

    /** 相邻分片重叠字符数 */
    private final int overlap;

    /**
     * Spring 注入构造（从 rag.agent.* 读参数）。
     * 注意：本类存在第二个 public 构造器（测试/手动用），必须显式 @Autowired 标注注入点，
     * 否则 Spring 多构造器无标注时回退无参构造，启动报 NoSuchMethodException。
     *
     * @param props Agent 参数配置（chunkSize/chunkOverlap）
     */
    @Autowired
    public TextChunker(AgentProperties props) {
        this(props.getChunkSize(), props.getChunkOverlap());
    }

    /**
     * 测试/手动构造（显式传入参数）。
     *
     * @param chunkSize 分片字符数
     * @param overlap   重叠字符数
     */
    public TextChunker(int chunkSize, int overlap) {
        // 防御：重叠必须小于分片大小，否则死循环
        if (overlap >= chunkSize) {
            throw new IllegalArgumentException("overlap 必须小于 chunkSize");
        }
        this.chunkSize = chunkSize;
        this.overlap = overlap;
    }

    /**
     * 按字符窗口切分文本。
     *
     * @param text 原文（可为 null/空白）
     * @return 分片列表；空白输入返回空列表
     */
    @Override
    public List<String> chunk(String text) {
        List<String> result = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return result;
        }
        // 归一化换行：统一为 \n，去掉行尾多余空格
        String normalized = text.replace("\r\n", "\n").replace("\r", "\n").trim();
        int n = normalized.length();
        // 步长 = 窗口 - 重叠，例如 500-50=450
        int step = chunkSize - overlap;
        for (int start = 0; start < n; start += step) {
            int end = Math.min(start + chunkSize, n);
            String piece = normalized.substring(start, end).trim();
            if (!piece.isEmpty()) {
                result.add(piece);
            }
            if (end >= n) {
                break; // 最后一片已覆盖全文，结束
            }
        }
        log.debug("[TextChunker] 原文 {} 字 -> {} 片", n, result.size());
        return result;
    }
}
