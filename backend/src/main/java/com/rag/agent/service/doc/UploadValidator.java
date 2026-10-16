package com.rag.agent.service.doc;

import com.rag.agent.common.BizException;
import com.rag.agent.common.ErrorCode;
import com.rag.agent.config.UploadProperties;
import lombok.extern.slf4j.Slf4j;
import org.apache.tika.Tika;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

/**
 * ============================================================================
 * 上传校验器 UploadValidator（P1 项2：扩展名白名单 + MIME 双检 + 大小/空文件）
 * ----------------------------------------------------------------------------
 * 校验顺序（任一失败即抛对应业务码，不落库/不写对象存储）：
 *   1. 空文件        → FILE_EMPTY（2007）
 *   2. 大小超 50MB   → FILE_TOO_LARGE（2006）
 *   3. 扩展名不在白名单（rag.upload.allowed-extensions）→ FILE_TYPE_NOT_ALLOWED（2004）
 *   4. Tika 嗅探字节实际 MIME，与扩展名声明不符（如 .pdf 实为文本）
 *                    → FILE_TYPE_MISMATCH（2005）
 *
 * 演示代码（Demo）：扩展名→MIME 家族宽松匹配（text/* 兼容 txt/md）；
 * 生产推荐写法（Prod）：接病毒扫描引擎、文件魔数二次校验、图片/文档分别走沙箱预览。
 */
@Slf4j
@Component
public class UploadValidator {

    /** 上传配置（白名单 / 大小上限） */
    private final UploadProperties props;

    /** Apache Tika（字节级 MIME 嗅探，tika-core 3.3.1） */
    private final Tika tika = new Tika();

    /**
     * Spring 构造注入。
     *
     * @param props 上传配置
     */
    public UploadValidator(UploadProperties props) {
        this.props = props;
    }

    /**
     * 校验上传文件，并返回一次性读取好的字节数组（供 DocService 直接写 MinIO，
     * 避免 MultipartFile 流被消费两次的兼容问题）。
     *
     * @param file multipart 文件
     * @return 文件字节（校验通过）
     */
    public byte[] validate(MultipartFile file) {
        // 1) 空文件
        if (file == null || file.isEmpty()) {
            throw new BizException(ErrorCode.FILE_EMPTY);
        }
        // 2) 大小上限（显式检查，比 spring multipart 抛 MaxUploadSizeExceededException 更早、码更明确）
        if (file.getSize() > props.getMaxFileSizeBytes()) {
            throw new BizException(ErrorCode.FILE_TOO_LARGE,
                    "size=" + file.getSize() + " > max=" + props.getMaxFileSizeBytes());
        }
        String filename = file.getOriginalFilename();
        // 3) 扩展名白名单
        String ext = extractExtension(filename);
        if (!props.getAllowedExtensions().contains(ext)) {
            throw new BizException(ErrorCode.FILE_TYPE_NOT_ALLOWED,
                    "ext=." + ext + "，允许: " + props.getAllowedExtensions());
        }
        // 4) 读字节 + Tika 嗅探真实 MIME
        final byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (Exception e) {
            throw new BizException(ErrorCode.BAD_REQUEST, "文件读取失败: " + e.getMessage());
        }
        if (bytes.length == 0) {
            throw new BizException(ErrorCode.FILE_EMPTY);
        }
        String detected = tika.detect(bytes, filename);
        log.info("[UploadValidator] 文件={}, size={}, ext={}, detectedMime={}", filename, bytes.length, ext, detected);
        if (!matchesExtension(ext, detected)) {
            throw new BizException(ErrorCode.FILE_TYPE_MISMATCH,
                    "声明扩展名 ." + ext + "，但内容实际为 " + detected);
        }
        return bytes;
    }

    /**
     * 从文件名提取小写扩展名（不含点）。
     *
     * @param filename 原始文件名
     * @return 扩展名（无点时返回空串）
     */
    private String extractExtension(String filename) {
        if (filename == null || filename.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "文件名不能为空");
        }
        int dot = filename.lastIndexOf('.');
        if (dot < 0 || dot == filename.length() - 1) {
            return "";
        }
        return filename.substring(dot + 1).toLowerCase();
    }

    /**
     * 扩展名家族 vs 嗅探 MIME 的匹配规则。
     *
     * @param ext     小写扩展名（无点）
     * @param detected Tika 嗅探结果
     * @return true=匹配
     */
    private boolean matchesExtension(String ext, String detected) {
        if (detected == null) {
            return false;
        }
        return switch (ext) {
            // PDF：必须是 application/pdf（伪装 .pdf 的文本/图片在此被拒）
            case "pdf" -> "application/pdf".equalsIgnoreCase(detected);
            // txt / md：文本家族（Tika 对中文 UTF-8 文本返回 text/plain）
            case "txt", "md" -> detected.startsWith("text/");
            // doc（OLE 老格式）：msword / tika-msoffice 均接受
            case "doc" -> detected.contains("msword") || detected.contains("tika-msoffice");
            // docx（OOXML）：wordprocessingml / tika-ooxml 均接受
            case "docx" -> detected.contains("wordprocessingml") || detected.contains("tika-ooxml");
            default -> false;
        };
    }
}
