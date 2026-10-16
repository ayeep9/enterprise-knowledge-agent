package com.rag.agent.config;

import io.milvus.v2.client.ConnectConfig;
import io.milvus.v2.client.MilvusClientV2;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * ============================================================================
 * Milvus 客户端配置
 * ----------------------------------------------------------------------------
 * 职责：
 *   构建并注入新客户端 {@link MilvusClientV2}（milvus-sdk-java 2.5.10，
 *   禁用已废弃的旧版 io.milvus.client.MilvusServiceClient）。
 *
 * 关键说明：
 *   - ConnectConfig.builder().uri(...) 仅描述连接目标，构造客户端时不立即建链；
 *     真正的 gRPC 连接在首次调用（hasCollection/insert/search）时建立，
 *     因此 Milvus 未启动时本 Bean 仍可创建，运行期调用失败会被各 Service 捕获。
 *
 * 生产注意事项（Prod）：
 *   - 演示代码（Demo）：无认证、单连接；
 *   - 生产推荐写法：开启鉴权 token、连接池参数调优、重试与熔断（Resilience4j）。
 */
@Slf4j
@Configuration
public class MilvusConfig {

    /**
     * 创建 MilvusClientV2 Bean。
     *
     * @param props Milvus 配置属性（uri/collection）
     * @return Milvus 新客户端实例；destroyMethod="close" 由容器负责释放
     */
    @Bean(destroyMethod = "close")
    public MilvusClientV2 milvusClient(MilvusProperties props) {
        // 框架语句：milvus-sdk-java 2.5.x 新客户端入口，uri 指向 gRPC 端口
        ConnectConfig connectConfig = ConnectConfig.builder()
                .uri(props.getUri())
                .build();
        log.info("[MilvusConfig] 初始化 MilvusClientV2, uri={}, collection={}",
                props.getUri(), props.getCollection());
        return new MilvusClientV2(connectConfig);
    }
}
