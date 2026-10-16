package com.rag.agent.service.parser;

import lombok.extern.slf4j.Slf4j;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.sax.BodyContentHandler;
import org.springframework.stereotype.Component;

import java.io.InputStream;

/**
 * ============================================================================
 * 文档解析器 DocParser（Apache Tika 3.3.1 AutoDetectParser）
 * ----------------------------------------------------------------------------
 * 职责：
 *   输入任意格式输入流（P1：PDF/TXT），自动嗅探 MIME 类型并提取纯文本。
 *
 * 框架语句说明：
 *   - {@link AutoDetectParser}：Tika 自动检测分发器，按文件头嗅探格式，
 *     PDF 走 PDFBox、纯文本走字符集探测；
 *   - {@link BodyContentHandler}(-1)：仅抽取正文（去掉脚本/样式），
 *     参数 -1 表示不限制写入长度（默认 100k 会截断长文档）。
 *
 * 生产注意事项（Prod）：
 *   - 演示代码（Demo）：同步解析、无密码 PDF、无 OCR（扫描件 PDF 提取为空）；
 *   - 生产推荐写法：解析异步化 + 限流、扫描件走 OCR（Tesseract）、
 *     超大文件分页读取、解析超时与资源回收。
 */
@Slf4j
@Component
public class DocParser {

    /** Tika 自动检测解析器（线程安全，可单例复用） */
    private final AutoDetectParser parser = new AutoDetectParser();

    /**
     * 解析输入流为纯文本。
     *
     * @param stream   文件输入流（调用方负责关闭）
     * @param filename 文件名（帮助 Tika 嗅探，可空）
     * @return 提取出的纯文本；解析失败抛异常由上层置 FAILED
     * @throws Exception Tika 解析异常（IO / 格式不支持）
     */
    public String parseToString(InputStream stream, String filename) throws Exception {
        // 框架语句：BodyContentHandler(-1) 表示不限制输出长度
        BodyContentHandler handler = new BodyContentHandler(-1);
        Metadata metadata = new Metadata();
        if (filename != null) {
            // Tika 3.x：RESOURCE_NAME_KEY 从 Metadata 迁移到 TikaCoreProperties
            metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, filename);
        }
        ParseContext context = new ParseContext();
        // 框架语句：AutoDetectParser.parse(内容, 处理器, 元数据, 上下文)
        parser.parse(stream, handler, metadata, context);
        String text = handler.toString();
        log.info("[DocParser] 解析完成 file={}, 提取文本 {} 字", filename,
                text == null ? 0 : text.length());
        return text == null ? "" : text;
    }
}
