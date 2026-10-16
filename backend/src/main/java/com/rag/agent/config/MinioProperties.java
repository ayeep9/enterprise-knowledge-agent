package com.rag.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * MinIO 对象存储配置属性（rag.minio.*）
 * ----------------------------------------------------------------------------
 * 对应契约 §2：minioadmin/minioadmin，桶 rag-docs。
 */
@Data
@ConfigurationProperties(prefix = "rag.minio")
public class MinioProperties {

    /** MinIO API 端点（本地 http://localhost:19000） */
    private String endpoint = "http://localhost:19000";

    /** Access Key */
    private String accessKey = "minioadmin";

    /** Secret Key */
    private String secretKey = "minioadmin";

    /** 原文件桶名（冻结：rag-docs） */
    private String bucket = "rag-docs";
}
