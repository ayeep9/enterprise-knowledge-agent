package com.rag.rag.vector;

import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.common.DataType;
import io.milvus.v2.common.IndexParam;
import io.milvus.v2.service.collection.request.AddFieldReq;
import io.milvus.v2.service.collection.request.CreateCollectionReq;
import io.milvus.v2.service.collection.request.HasCollectionReq;
import io.milvus.v2.service.collection.request.LoadCollectionReq;
import com.rag.rag.config.EmbeddingProperties;
import com.rag.rag.config.MilvusProperties;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * Milvus Collection 管理器 MilvusCollectionManager（契约 §6 schema 冻结）
 * ----------------------------------------------------------------------------
 * 职责：
 *   应用启动时幂等创建 collection「rag_chunks」：
 *     fields:  pk int64(autoID=id) / doc_id int64 / chunk_index int64 /
 *              content varchar(65535) / vector float_vector(dim=配置) / title varchar(255)
 *     index:   vector AUTOINDEX，metric COSINE
 *
 * 关键说明：
 *   - 启动失败不阻断应用（catch 后打 warn）——Milvus 未就绪时应用仍可启动，
 *     后续上传/问答调用时会再报错；演示环境常见「先起应用后起 Milvus」。
 *   - 建完即 loadCollection，否则 search 报 collection not loaded。
 *
 * 生产注意事项（Prod）：
 *   - 演示代码（Demo）：schema 变更需 drop 重建；
 *   - 生产推荐写法：schema 版本化 + 双写迁移（新老 collection 并行），
 *     embedding 维度调整必须重建 collection（Milvus 不支持改向量维度）。
 */
@Slf4j
@Component
public class MilvusCollectionManager {

    /** Milvus 客户端 */
    private final MilvusClientV2 client;

    /** Milvus 配置 */
    private final MilvusProperties milvusProps;

    /** Embedding 配置（提供向量维度） */
    private final EmbeddingProperties embeddingProps;

    /**
     * Spring 构造注入。
     *
     * @param client         MilvusClientV2
     * @param milvusProps    Milvus 配置
     * @param embeddingProps Embedding 配置（dim）
     */
    public MilvusCollectionManager(MilvusClientV2 client,
                                   MilvusProperties milvusProps,
                                   EmbeddingProperties embeddingProps) {
        this.client = client;
        this.milvusProps = milvusProps;
        this.embeddingProps = embeddingProps;
    }

    /**
     * 启动钩子：幂等 ensureCollection + load。
     */
    @PostConstruct
    public void ensureCollection() {
        try {
            String collection = milvusProps.getCollection();
            // 框架语句：hasCollection 探测是否已存在，存在则直接 load
            Boolean exists = client.hasCollection(HasCollectionReq.builder()
                    .collectionName(collection).build());
            if (Boolean.TRUE.equals(exists)) {
                log.info("[MilvusCollectionManager] collection 已存在: {}，跳过创建", collection);
                load();
                return;
            }

            // 1) 构造 schema（框架语句：client.createSchema() 新建空 schema）
            CreateCollectionReq.CollectionSchema schema = client.createSchema();
            // 主键 id：int64 + 自增（写入时不传 id）
            schema.addField(AddFieldReq.builder()
                    .fieldName("id").dataType(DataType.Int64)
                    .isPrimaryKey(true).autoID(true)
                    .build());
            // 业务字段 doc_id：与 MySQL documents.doc_id 对齐，权限过滤下推字段
            schema.addField(AddFieldReq.builder()
                    .fieldName("doc_id").dataType(DataType.Int64)
                    .isPartitionKey(false)
                    .build());
            schema.addField(AddFieldReq.builder()
                    .fieldName("chunk_index").dataType(DataType.Int64).build());
            // 正文 varchar 最大 65535
            schema.addField(AddFieldReq.builder()
                    .fieldName("content").dataType(DataType.VarChar).maxLength(65535).build());
            // 向量字段：维度由 embedding.dimension 决定（默认 1024，bge-m3）
            schema.addField(AddFieldReq.builder()
                    .fieldName("vector").dataType(DataType.FloatVector)
                    .dimension(embeddingProps.getDimension())
                    .build());
            schema.addField(AddFieldReq.builder()
                    .fieldName("title").dataType(DataType.VarChar).maxLength(255).build());

            // 2) 向量索引：AUTOINDEX(HNSW) + COSINE（契约冻结）
            IndexParam vectorIndex = IndexParam.builder()
                    .fieldName("vector")
                    .indexType(IndexParam.IndexType.AUTOINDEX)
                    .metricType(IndexParam.MetricType.COSINE)
                    .build();

            // 3) 创建 collection
            // P7：分片数来自 rag.milvus.shards-num（Nacos 可下发，默认 1，仅影响新建 collection）
            CreateCollectionReq req = CreateCollectionReq.builder()
                    .collectionName(collection)
                    .collectionSchema(schema)
                    .databaseName(milvusProps.getDatabase())
                    .numShards(milvusProps.getShardsNum())
                    .indexParams(java.util.List.of(vectorIndex))
                    .build();
            client.createCollection(req);
            log.info("[MilvusCollectionManager] collection 创建成功: {}, dim={}",
                    collection, embeddingProps.getDimension());
            load();
        } catch (Exception e) {
            // 不阻断启动：演示环境 Milvus 可能尚未就绪
            log.warn("[MilvusCollectionManager] 建集合失败（不阻断启动，稍后调用时再报错）: {}", e.getMessage());
        }
    }

    /**
     * 加载 collection 到内存（search 前置条件）。
     */
    public void load() {
        try {
            client.loadCollection(LoadCollectionReq.builder()
                    .collectionName(milvusProps.getCollection())
                    .build());
        } catch (Exception e) {
            log.warn("[MilvusCollectionManager] loadCollection 失败: {}", e.getMessage());
        }
    }
}
