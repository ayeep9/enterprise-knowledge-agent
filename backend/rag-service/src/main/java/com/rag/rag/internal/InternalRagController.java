package com.rag.rag.internal;

import com.rag.common.dto.response.DocDTO;
import com.rag.common.dto.response.RecycleDTO;
import com.rag.rag.doc.DocService;
import com.rag.rag.ingest.IngestDedupService;
import com.rag.rag.retrieve.Bm25Index;
import com.rag.rag.retrieve.HybridChunk;
import com.rag.rag.retrieve.HybridRetriever;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.stream.Collectors;
import org.springframework.web.multipart.MultipartFile;

/**
 * ============================================================================
 * P4-1 rag-service 内部 REST 契约（/internal 前缀，服务间调用，不对公网暴露）
 * ----------------------------------------------------------------------------
 * 职责：把 HybridRetriever 混合检索 + DocService 文档域操作远程化，
 *       供 gateway / agent 经 OpenFeign 调用。
 * 演示（Demo）：内网调用靠静态 X-Internal-Token 鉴权（生产推荐：mTLS + 内部证书）。
 * 契约：
 *   POST /internal/retrieve               混合检索（query + visibleDocIds → chunks[含 content]）
 *   POST /internal/doc/upload             上传文档（base64 JSON 转发，避免 multipart-over-feign）
 *   GET  /internal/doc/list?ownerId=      文档列表
 *   POST /internal/doc/{docId}/soft-delete?userId=   软删（入回收站）
 *   GET  /internal/doc/recycle?ownerId=&limit=&offset=  回收站分页
 *   POST /internal/doc/{docId}/restore?userId=        恢复
 *   POST /internal/doc/{docId}/purge?userId=         彻底删
 *   POST /internal/bm25/rebuild             P9 从 Milvus 反查全部切片全量重建 BM25 索引（运维/脚本）
 *   GET  /internal/bm25/status              P9 BM25 索引与摄入去重运行状态（脚本 status 采集）
 */
@Slf4j
@RestController
@RequestMapping("/internal")
public class InternalRagController {

    private final HybridRetriever retriever;
    private final DocService docService;
    private final JdbcTemplate jdbcTemplate;
    /** P9：BM25 索引（/internal/bm25/* 运维端点） */
    private final Bm25Index bm25Index;
    /** P9：摄入去重服务（可为 null，仅影响 status 展示） */
    private final IngestDedupService dedupService;

    public InternalRagController(HybridRetriever retriever, DocService docService, JdbcTemplate jdbcTemplate,
                                 Bm25Index bm25Index,
                                 @org.springframework.beans.factory.annotation.Autowired(required = false)
                                 IngestDedupService dedupService) {
        this.retriever = retriever;
        this.docService = docService;
        this.jdbcTemplate = jdbcTemplate;
        this.bm25Index = bm25Index;
        this.dedupService = dedupService;
    }

    /**
     * P4-2 Seata 演示专用：单条 UPDATE documents SET deleted_at（无 outbox/Milvus 旁路写）。
     * ----------------------------------------------------------------------------
     * 为什么不直接复用 DocService.softDelete：软删在一个请求里跨了「documents 软删 +
     * recycle_outbox PENDING→SUCCEEDED」两次写，AT 快照与最终状态不一致，回滚时
     * Seata 报 dirty undo log（真实工程问题，见 distributed-p4-seata.md）。
     * 演示目的是验证「两端分支在同一全局事务里提交/回滚」，故此处用最小单表写，
     * 业务语义等价（都是把 deleted_at 打上时间戳），不影响生产软删链路。
     */
    @PostMapping("/seata/mark-deleted")
    public Map<String, Object> markDeleted(@RequestParam Long docId) {
        // 单条 UPDATE，AT 快照前后镜像清晰，回滚可干净补偿
        int rows = jdbcTemplate.update(
                "UPDATE documents SET deleted_at = NOW() WHERE doc_id = ?", docId);
        log.info("[InternalRag] /internal/seata/mark-deleted docId={} rows={}", docId, rows);
        return Map.of("docId", docId, "marked", rows > 0);
    }

    /**
     * 远程检索：query + 可见 docIds → 命中片段列表（含完整 content，供远端子代理重建 HybridChunk）。
     */
    @PostMapping("/retrieve")
    public Map<String, Object> retrieve(@RequestBody Map<String, Object> body) {
        String query = String.valueOf(body.getOrDefault("query", ""));
        @SuppressWarnings("unchecked")
        Set<Long> visible = ((List<Number>) body.getOrDefault("visibleDocIds", List.of()))
                .stream().map(Number::longValue).collect(Collectors.toSet());
        List<HybridChunk> hits = retriever.retrieve(query, visible);
        List<Map<String, Object>> chunks = new ArrayList<>();
        for (HybridChunk h : hits) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("docId", h.docId());
            m.put("chunkIndex", h.chunkIndex());
            m.put("title", h.title());
            String c = h.content() == null ? "" : h.content();
            m.put("content", c);
            m.put("snippet", c.length() > 120 ? c.substring(0, 120) + "…" : c);
            chunks.add(m);
        }
        log.info("[InternalRag] /internal/retrieve query={} 命中{}片", query, hits.size());
        return Map.of("hitCount", hits.size(), "chunks", chunks);
    }

    /**
     * 远程上传：网关把 MultipartFile 读成 base64 JSON 转发，此处还原为 MockMultipartFile 走原 DocService。
     */
    @PostMapping("/doc/upload")
    public DocDTO upload(@RequestBody Map<String, Object> body) {
        String ownerId = String.valueOf(body.get("ownerId"));
        String title = body.get("title") == null ? null : String.valueOf(body.get("title"));
        String originalFilename = String.valueOf(body.getOrDefault("originalFilename", "upload.txt"));
        String contentType = String.valueOf(body.getOrDefault("contentType", "text/plain"));
        byte[] bytes = Base64.getDecoder().decode(String.valueOf(body.get("base64")));
        MultipartFile file = new InMemoryMultipartFile(originalFilename, contentType, bytes);
        log.info("[InternalRag] /internal/doc/upload owner={} file={} bytes={}",
                ownerId, originalFilename, bytes.length);
        return docService.upload(file, title, ownerId);
    }

    /** 远程文档列表（按 owner 过滤）。 */
    @GetMapping("/doc/list")
    public List<DocDTO> list(@RequestParam("ownerId") String ownerId) {
        List<DocDTO> list = docService.list(ownerId);
        log.info("[InternalRag] /internal/doc/list owner={} 共{}条", ownerId, list.size());
        return list;
    }

    /** 远程软删（入回收站）。 */
    @PostMapping("/doc/{docId}/soft-delete")
    public Map<String, Object> softDelete(@PathVariable Long docId,
                                           @RequestParam("userId") String userId) {
        docService.softDelete(docId, userId);
        log.info("[InternalRag] /internal/doc/{}/soft-delete by={}", docId, userId);
        return Map.of("docId", docId, "deleted", true);
    }

    /** 远程回收站分页。 */
    @GetMapping("/doc/recycle")
    public Map<String, Object> recycle(@RequestParam("ownerId") String ownerId,
                                      @RequestParam(defaultValue = "20") int limit,
                                      @RequestParam(defaultValue = "0") int offset) {
        List<RecycleDTO> records = docService.listRecycle(ownerId, limit, offset);
        long total = docService.countRecycle(ownerId);
        return Map.of("records", records, "total", total);
    }

    /** 远程恢复。 */
    @PostMapping("/doc/{docId}/restore")
    public DocDTO restore(@PathVariable Long docId,
                          @RequestParam("userId") String userId) {
        log.info("[InternalRag] /internal/doc/{}/restore by={}", docId, userId);
        return docService.restore(docId, userId);
    }

    /** 远程彻底删。 */
    @PostMapping("/doc/{docId}/purge")
    public Map<String, Object> purge(@PathVariable Long docId,
                                    @RequestParam("userId") String userId) {
        docService.purge(docId, userId);
        log.info("[InternalRag] /internal/doc/{}/purge by={}", docId, userId);
        return Map.of("docId", docId, "purged", true);
    }

    /**
     * P9：从 Milvus 反查全部切片并全量重建 BM25 索引。
     * ----------------------------------------------------------------------------
     * 用途：bm25 持久化文件丢失/损坏、或存量数据未走持久化链路时的一次性重建。
     * 幂等：重建会先清空内存索引再按 Milvus 现状灌入，最后原子落盘（开关关闭时只重建内存）。
     */
    @PostMapping("/bm25/rebuild")
    public Map<String, Object> rebuildBm25() {
        long begin = System.currentTimeMillis();
        int chunks = docService.rebuildBm25Index();
        long cost = System.currentTimeMillis() - begin;
        int indexed = bm25Index.size();
        log.info("[InternalRag] /internal/bm25/rebuild 完成 反查切片={} 索引切片={} 版本={} 耗时={}ms",
                chunks, indexed, bm25Index.indexVersion(), cost);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("rebuilt", true);
        body.put("chunks", indexed);
        body.put("version", bm25Index.indexVersion());
        body.put("elapsedMs", cost);
        return body;
    }

    /**
     * P9：BM25 持久化 + 摄入去重状态（供 scripts/rag-retrieval-mode.ps1 status 采集）。
     */
    @GetMapping("/bm25/status")
    public Map<String, Object> bm25Status() {
        Map<String, Object> body = new LinkedHashMap<>();
        Map<String, Object> bm25 = new LinkedHashMap<>();
        bm25.put("indexedChunks", bm25Index.size());
        bm25.put("indexVersion", bm25Index.indexVersion());
        bm25.put("persistEnabled", bm25Index.persistEnabled());
        bm25.put("persistFile", bm25Index.persistFile());
        body.put("bm25", bm25);
        Map<String, Object> dedup = new LinkedHashMap<>();
        if (dedupService != null) {
            dedup.put("enabled", dedupService.enabled());
            dedup.put("force", dedupService.force());
            dedup.put("chunkSimilarityThreshold", dedupService.chunkSimilarityThreshold());
            dedup.put("registeredDocs", dedupService.registeredDocs());
            dedup.put("storeFile", dedupService.storeFile());
        } else {
            dedup.put("enabled", false);
            dedup.put("registeredDocs", 0);
            dedup.put("storeFile", null);
        }
        body.put("dedup", dedup);
        return body;
    }

    /**
     * 内存 MultipartFile：把 base64 转发字节还原为 DocService 期望的上传对象（避免引入 spring-test 运行期依赖）。
     */
    private record InMemoryMultipartFile(String originalFilename, String contentType,
                                        byte[] content) implements MultipartFile {
        @Override public String getName() { return "file"; }
        @Override public String getOriginalFilename() { return originalFilename; }
        @Override public String getContentType() { return contentType; }
        @Override public boolean isEmpty() { return content.length == 0; }
        @Override public long getSize() { return content.length; }
        @Override public byte[] getBytes() { return content; }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(content); }
        @Override public void transferTo(java.io.File dest) throws IOException {
            java.nio.file.Files.write(dest.toPath(), content);
        }
    }
}
