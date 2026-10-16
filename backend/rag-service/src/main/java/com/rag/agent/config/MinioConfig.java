package com.rag.agent.config;

import io.minio.MinioClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ============================================================================
 * MinIO 对象存储客户端配置
 * ----------------------------------------------------------------------------
 * 职责：构建 MinioClient（minio 8.5.17），用于文档原文件上传/下载/删除。
 * 桶 rag-docs 的幂等创建在 {@code vector/MinioBucketInitializer}（DocService 启动时）完成。
 */
@Slf4j
@Configuration
public class MinioConfig {

    /**
     * 创建 MinioClient Bean。
     *
     * @param props MinIO 配置属性（endpoint/ak/sk/bucket）
     * @return MinioClient 实例
     */
    @Bean
    public MinioClient minioClient(MinioProperties props) {
        log.info("[MinioConfig] 初始化 MinioClient, endpoint={}, bucket={}",
                props.getEndpoint(), props.getBucket());
        // 框架语句：MinIO 官方 Builder 链式装配端点与凭据
        return MinioClient.builder()
                .endpoint(props.getEndpoint())
                .credentials(props.getAccessKey(), props.getSecretKey())
                .build();
    }
}
