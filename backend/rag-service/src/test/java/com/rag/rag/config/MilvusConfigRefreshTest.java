package com.rag.rag.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.context.config.annotation.RefreshScope;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P7：Milvus 配置刷新能力单测。
 *
 * <p>覆盖点：</p>
 * <ul>
 *   <li>MilvusClientV2 Bean 带 {@link RefreshScope}，Nacos 变更 rag.milvus.uri 时可重建（无需重启）；</li>
 *   <li>MilvusProperties 可重新绑定（setter 生效），默认值与冻结契约一致（19531 / rag_chunks）。</li>
 * </ul>
 *
 * <p>端到端的“Nacos 下发 → 客户端重建 → 检索仍可用”由交付门禁③实测（日志
 * `[MilvusConfig] (re)build MilvusClientV2, uri=...`）覆盖。</p>
 */
class MilvusConfigRefreshTest {

    @Test
    @DisplayName("milvusClient Bean 标注 @RefreshScope（Nacos 刷新时销毁旧客户端并按新 uri 重建）")
    void clientBeanIsRefreshScoped() throws NoSuchMethodException {
        Method beanMethod = MilvusConfig.class.getMethod("milvusClient", MilvusProperties.class);

        assertThat(beanMethod.isAnnotationPresent(RefreshScope.class))
                .as("milvusClient 必须带 @RefreshScope，否则 rag.milvus.uri 变更不会生效")
                .isTrue();
        assertThat(beanMethod.getAnnotation(RefreshScope.class)).isNotNull();
    }

    @Test
    @DisplayName("MilvusProperties 可重新绑定：修改 uri 后 getter 返回新值（模拟 Nacos 刷新重绑定）")
    void propertiesAreRebindable() {
        MilvusProperties props = new MilvusProperties();
        assertThat(props.getUri()).isEqualTo("http://localhost:19531");
        assertThat(props.getCollection()).isEqualTo("rag_chunks");

        props.setUri("http://127.0.0.1:19530");
        assertThat(props.getUri()).isEqualTo("http://127.0.0.1:19530");

        props.setCollection("rag_chunks");
        assertThat(props.getCollection()).isEqualTo("rag_chunks");
    }

    @Test
    @DisplayName("默认连接参数符合冻结契约（connectTimeoutMs=5000）")
    void defaultConnectTimeout() {
        assertThat(new MilvusProperties().getConnectTimeoutMs()).isEqualTo(5000L);
    }
}
