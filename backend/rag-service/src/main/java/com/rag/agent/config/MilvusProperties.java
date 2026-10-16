package com.rag.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * Milvus 向量库配置属性（rag.milvus.*）
 * ----------------------------------------------------------------------------
 * 对应 application.yml / application-docker.yml：
 *   本地 localhost:19531；容器 rag-milvus:19530。无认证（契约 §2）。
 */
@Data
@ConfigurationProperties(prefix = "rag.milvus")
public class MilvusProperties {

    /** Milvus gRPC 地址（本地 http://localhost:19531） */
    private String uri = "http://localhost:19531";

    /** Collection 名（契约冻结：rag_chunks） */
    private String collection = "rag_chunks";

    /** 建连超时（毫秒） */
    private long connectTimeoutMs = 5000L;
}
