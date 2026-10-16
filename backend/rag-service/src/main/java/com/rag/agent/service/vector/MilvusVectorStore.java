package com.rag.agent.service.vector;

import com.google.gson.JsonObject;
import io.milvus.v2.client.MilvusClientV2;
import io.milvus.v2.common.IndexParam;
import io.milvus.v2.service.collection.request.LoadCollectionReq;
import io.milvus.v2.service.vector.request.DeleteReq;
import io.milvus.v2.service.vector.request.InsertReq;
import io.milvus.v2.service.vector.request.SearchReq;
import io.milvus.v2.service.vector.request.data.FloatVec;
import io.milvus.v2.service.vector.response.SearchResp;
import com.rag.agent.config.MilvusProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * Milvus 向量存储 MilvusVectorStore（契约 §6 collection: rag_chunks）
 * ----------------------------------------------------------------------------
 * 职责：
 *   1. 写入：文档切片 + 向量批量 insert；
 *   2. 检索：ANN topK + 权限过滤表达式下推（filter）；
 *   3. 删除：按 doc_id 清理某文档全部切片。
 *
 * 框架语句说明：
 *   - insert 行用 gson {@link JsonObject} 组装（Milvus SDK 2.5.x 行格式）；
 *   - search 入参向量用 {@link FloatVec} 包装；filter 为 Milvus 布尔表达式。
 */
@Slf4j
@Component
public class MilvusVectorStore {

    /** Milvus 客户端 */
    private final MilvusClientV2 client;

    /** 配置 */
    private final MilvusProperties props;

    /**
     * Spring 构造注入。
     *
     * @param client Milvus 客户端
     * @param props  Milvus 配置
     */
    public MilvusVectorStore(MilvusClientV2 client, MilvusProperties props) {
        this.client = client;
        this.props = props;
    }

    /**
     * 批量写入切片向量。
     *
     * @param rows 切片行（docId/chunkIndex/content/title/vector）
     */
    public void insertChunks(List<ChunkRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        List<JsonObject> data = new ArrayList<>(rows.size());
        for (ChunkRow r : rows) {
            JsonObject row = new JsonObject();
            row.addProperty("doc_id", r.docId());
            row.addProperty("chunk_index", r.chunkIndex());
            row.addProperty("content", r.content());
            row.addProperty("title", r.title() == null ? "" : r.title());
            // 向量字段：gson 数组
            row.add("vector", toJsonArray(r.vector()));
            data.add(row);
        }
        // 框架语句：InsertReq 传入 collection + 行列表
        client.insert(InsertReq.builder()
                .collectionName(props.getCollection())
                .data(data)
                .build());
        // insert 后需重新 load，保证新数据可被搜到（幂等）
        client.loadCollection(LoadCollectionReq.builder()
                .collectionName(props.getCollection()).build());
        log.info("[MilvusVectorStore] 写入 {} 片, docId={}", rows.size(), rows.get(0).docId());
    }

    /**
     * ANN 检索（带权限过滤表达式下推）。
     *
     * @param queryVector 查询向量
     * @param topK        返回条数
     * @param filterExpr  Milvus 过滤表达式（如 doc_id in [1,2]；空串表示不过滤）
     * @return 命中片段列表（按相似度降序）
     */
    public List<RetrievedChunk> search(List<Float> queryVector, int topK, String filterExpr) {
        SearchReq.SearchReqBuilder<?, ?> b = SearchReq.builder()
                .collectionName(props.getCollection())
                .annsField("vector")
                .data(List.of(new FloatVec(queryVector)))
                .topK(topK)
                .metricType(IndexParam.MetricType.COSINE)
                .outputFields(List.of("doc_id", "chunk_index", "content", "title"));
        if (filterExpr != null && !filterExpr.isBlank()) {
            b.filter(filterExpr);
        }
        SearchResp resp = client.search(b.build());
        List<RetrievedChunk> out = new ArrayList<>();
        if (resp.getSearchResults().isEmpty()) {
            return out;
        }
        for (SearchResp.SearchResult sr : resp.getSearchResults().get(0)) {
            Map<String, Object> entity = sr.getEntity();
            out.add(new RetrievedChunk(
                    asLong(entity.get("doc_id")),
                    asInt(entity.get("chunk_index")),
                    String.valueOf(entity.getOrDefault("title", "")),
                    String.valueOf(entity.getOrDefault("content", "")),
                    sr.getScore() == null ? 0f : sr.getScore()));
        }
        return out;
    }

    /**
     * 按 doc_id 删除全部切片。
     *
     * @param docId 文档 ID
     */
    public void deleteByDocId(long docId) {
        client.delete(DeleteReq.builder()
                .collectionName(props.getCollection())
                .filter("doc_id in [" + docId + "]")
                .build());
        log.info("[MilvusVectorStore] 删除 docId={} 全部切片", docId);
    }

    /**
     * List&lt;Float&gt; → gson 数组。
     *
     * @param vec 向量
     * @return JsonArray
     */
    private com.google.gson.JsonArray toJsonArray(List<Float> vec) {
        com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
        for (Float f : vec) {
            arr.add(f);
        }
        return arr;
    }

    /**
     * 宽松转 long（Milvus 返回数字可能是 Integer/Long/Double）。
     *
     * @param v 原始值
     * @return long
     */
    private long asLong(Object v) {
        if (v instanceof Number n) {
            return n.longValue();
        }
        return Long.parseLong(String.valueOf(v));
    }

    /**
     * 宽松转 int。
     *
     * @param v 原始值
     * @return int
     */
    private int asInt(Object v) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        return Integer.parseInt(String.valueOf(v));
    }

    /**
     * 写入切片行（record 不可变）。
     *
     * @param docId      文档 ID
     * @param chunkIndex 片段序号
     * @param content    片段文本
     * @param title      文档标题
     * @param vector     向量
     */
    public record ChunkRow(long docId, int chunkIndex, String content, String title, List<Float> vector) {
    }

    /**
     * 检索命中片段。
     *
     * @param docId      文档 ID
     * @param chunkIndex 片段序号
     * @param title       文档标题
     * @param content    片段文本
     * @param score      相似度
     */
    public record RetrievedChunk(long docId, int chunkIndex, String title, String content, float score) {
    }
}
