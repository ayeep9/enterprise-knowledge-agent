package com.rag.rag.config;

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

    /**
     * Milvus 逻辑库（database）名，默认 default。
     * <p>P7 支持 Nacos 下发（rag.milvus.database），客户端重建后生效。</p>
     */
    private String database = "default";

    /**
     * 新建 collection 时的分片数（shard），默认 1。
     * <p>P7 支持 Nacos 下发（rag.milvus.shards-num）。仅对**新建** collection 生效；
     * 已存在的 rag_chunks 不受影响（改分片需重建 collection，不在本次范围）。</p>
     */
    private int shardsNum = 1;
}
