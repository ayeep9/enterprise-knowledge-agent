package com.rag.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/**
 * ============================================================================
 * 上传校验配置属性（P1 项2：rag.upload.*）
 * ----------------------------------------------------------------------------
 * 演示代码（Demo）：扩展名白名单 + Tika 字节级 MIME 双检，大小硬上限 50MB；
 * 生产推荐写法（Prod）：上传走独立审核流（病毒扫描/沙箱预览），
 *   大文件直传对象存储（预签名 URL），服务端只做元数据落库。
 */
@Data
@ConfigurationProperties(prefix = "rag.upload")
public class UploadProperties {

    /** 允许的扩展名白名单（小写，不含点） */
    private List<String> allowedExtensions = List.of("pdf", "txt", "md", "doc", "docx");

    /** 大小上限（字节），默认 50MB = 50 * 1024 * 1024；与 spring.servlet.multipart.max-file-size 对齐 */
    private long maxFileSizeBytes = 50L * 1024 * 1024;
}
