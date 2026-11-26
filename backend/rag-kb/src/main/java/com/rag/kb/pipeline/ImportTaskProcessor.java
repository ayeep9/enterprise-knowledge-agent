package com.rag.kb.pipeline;

import com.rag.agent.toolkit.audit.ImportAuditStatus;
import com.rag.common.entity.DocEntity;
import com.rag.common.entity.DocPermissionEntity;
import com.rag.common.repository.DocPermissionRepository;
import com.rag.common.repository.DocumentRepository;
import com.rag.kb.audit.ImportAuditPublisher;
import com.rag.kb.config.ImportProperties;
import com.rag.kb.entity.ImportTaskStatus;
import com.rag.kb.entity.KbImportTaskEntity;
import com.rag.kb.mq.ImportTaskMessage;
import com.rag.kb.repository.KbImportTaskRepository;
import com.rag.kb.retrieval.cache.event.CacheInvalidationPublisher;
import com.rag.rag.embedding.EmbeddingClient;
import com.rag.rag.ingest.IngestDedupService;
import com.rag.rag.parser.DocParser;
import com.rag.rag.parser.TextChunker;
import com.rag.rag.retrieve.Bm25Index;
import com.rag.rag.vector.MilvusVectorStore;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import com.rag.rag.config.MinioProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 * 导入任务处理器 ImportTaskProcessor（P17）
 * ----------------------------------------------------------------------------
 * 单次尝试的完整处理：确保文档行 → 解析 → 分片（复用 TextChunker）→ P9 折叠 →
 * Embedding（复用 SpringAI 模型底座）→ Milvus + BM25 写入 → 授权 → 状态 SUCCESS。
 * 失败按 {@link ImportExceptionClassifier} 分流：可重试 → RETRY（消费者投递重试队列），
 * 重试耗尽 → DEAD，不可重试 → FAILED（门禁②）。
 * 全程写审计事件（门禁⑦）。不触碰检索/重排链路（P8/P9），只做写入。
 * ============================================================================
 */
@Service
public class ImportTaskProcessor {

    private static final Logger log = LoggerFactory.getLogger(ImportTaskProcessor.class);

    private final ImportProperties props;

    private final ImportExceptionClassifier classifier;

    private final ImportRetryPolicy retryPolicy;

    private final KbImportTaskRepository taskRepository;

    private final DocumentRepository documentRepository;

    private final DocPermissionRepository permissionRepository;

    private final MinioClient minioClient;

    private final MinioProperties minioProperties;

    private final DocParser parser;

    private final TextChunker chunker;

    private final IngestDedupService dedup;

    private final EmbeddingClient embeddingClient;

    private final MilvusVectorStore vectorStore;

    private final Bm25Index bm25Index;

    private final ImportAuditPublisher audit;

    /** P20：检索缓存失效发布器（可选注入，缺失时跳过，不阻断导入）。 */
    private CacheInvalidationPublisher cacheInvalidationPublisher;

    /**
     * P20：缓存失效发布器 setter 注入（保持 P17 构造器签名与既有单测不变）。
     *
     * @param publisher 缓存失效发布器
     */
    @Autowired(required = false)
    public void setCacheInvalidationPublisher(CacheInvalidationPublisher publisher) {
        this.cacheInvalidationPublisher = publisher;
    }

    /**
     * Spring 构造注入（复用 rag-service 现有解析/分片/向量化组件，不重复造轮子）。
     *
     * @param props               导入配置
     * @param classifier          异常分类器
     * @param retryPolicy         重试策略
     * @param taskRepository      任务仓库
     * @param documentRepository  文档仓库
     * @param permissionRepository 文档权限仓库
     * @param minioClient         MinIO 客户端
     * @param minioProperties     MinIO 配置
     * @param parser              Tika 解析器
     * @param chunker             文本分片器
     * @param dedup               P9 摄入去重服务
     * @param embeddingClient     向量化客户端
     * @param vectorStore         Milvus 向量写入
     * @param bm25Index           BM25 索引
     * @param audit               导入审计
     */
    public ImportTaskProcessor(ImportProperties props,
                               ImportExceptionClassifier classifier,
                               ImportRetryPolicy retryPolicy,
                               KbImportTaskRepository taskRepository,
                               DocumentRepository documentRepository,
                               DocPermissionRepository permissionRepository,
                               MinioClient minioClient,
                               MinioProperties minioProperties,
                               DocParser parser,
                               TextChunker chunker,
                               IngestDedupService dedup,
                               EmbeddingClient embeddingClient,
                               MilvusVectorStore vectorStore,
                               Bm25Index bm25Index,
                               ImportAuditPublisher audit) {
        this.props = props;
        this.classifier = classifier;
        this.retryPolicy = retryPolicy;
        this.taskRepository = taskRepository;
        this.documentRepository = documentRepository;
        this.permissionRepository = permissionRepository;
        this.minioClient = minioClient;
        this.minioProperties = minioProperties;
        this.parser = parser;
        this.chunker = chunker;
        this.dedup = dedup;
        this.embeddingClient = embeddingClient;
        this.vectorStore = vectorStore;
        this.bm25Index = bm25Index;
        this.audit = audit;
    }

    /**
     * 处理一条导入消息（幂等：已终态任务直接跳过）。
     *
     * @param message 消息
     * @return 处理结果
     */
    public ImportResult handle(ImportTaskMessage message) {
        long start = System.currentTimeMillis();
        KbImportTaskEntity task = taskRepository.findById(message.taskId()).orElse(null);
        if (task == null) {
            log.warn("[KbImport] 任务不存在，忽略消息 taskId={}", message.taskId());
            return ImportResult.skipped();
        }
        if (task.getStatus() != null && task.getStatus().terminal()) {
            log.info("[KbImport] 任务已终态，忽略重复消息 taskId={} status={}", task.getId(), task.getStatus());
            return ImportResult.skipped();
        }
        try {
            return process(task, message, start);
        } catch (Exception e) {
            return fail(task, message, e, start);
        }
    }

    /** 正常流程。 */
    private ImportResult process(KbImportTaskEntity task, ImportTaskMessage message, long start) {
        Long taskId = task.getId();
        DocEntity doc = ensureDoc(task);
        markStatus(task, ImportTaskStatus.PARSING, start);
        audit.publish(ImportAuditStatus.PARSING, task.getOwnerId(), task.getTraceId(), taskId,
                task.getKbId(), "开始解析 " + task.getFilename(), System.currentTimeMillis() - start);

        String text = parse(task);
        List<String> chunks = chunker.chunk(text);
        if (chunks.isEmpty()) {
            throw new ImportNonRetryableException("PARSE_EMPTY", "分片为空（无可入库文本）");
        }
        task.setChunkTotal(chunks.size());
        markStatus(task, ImportTaskStatus.CHUNKING, start);

        List<IngestDedupService.FoldedChunk> kept = fold(chunks);
        if (kept.isEmpty()) {
            throw new ImportNonRetryableException("PARSE_EMPTY", "分片为空（去重折叠后无剩余切片）");
        }
        int folded = chunks.size() - kept.size();
        audit.publish(ImportAuditStatus.CHUNKED, task.getOwnerId(), task.getTraceId(), taskId,
                task.getKbId(), "分片完成：原始 " + chunks.size() + " 片，入库 " + kept.size()
                        + " 片（去重折叠 " + folded + " 片）", System.currentTimeMillis() - start);

        List<String> texts = new ArrayList<>(kept.size());
        for (IngestDedupService.FoldedChunk c : kept) {
            texts.add(c.content());
        }

        // P30：写入分片前校验租户分片配额（超限抛 TENANT_QUOTA_EXCEEDED，任务失败并联动 P25 工单）。
        com.rag.common.tenant.TenantQuotaHook quotaHook = com.rag.common.tenant.TenantQuotaHook.get();
        if (quotaHook != null) {
            String tenant = doc.getTenantId() == null
                    ? com.rag.common.tenant.TenantContext.DEFAULT_TENANT : doc.getTenantId();
            quotaHook.checkChunk(tenant, kept.size());
        }
        markStatus(task, ImportTaskStatus.EMBEDDING, start);
        List<List<Float>> vectors = embeddingClient.embed(texts);
        if (vectors == null || vectors.size() != texts.size()) {
            throw new IllegalStateException("向量化结果数量与分片不一致（期望 " + texts.size() + "）");
        }
        List<MilvusVectorStore.ChunkRow> rows = new ArrayList<>(kept.size());
        for (int i = 0; i < kept.size(); i++) {
            rows.add(new MilvusVectorStore.ChunkRow(
                    doc.getDocId(), kept.get(i).chunkIndex(), texts.get(i), doc.getTitle(), vectors.get(i)));
        }
        // 幂等重放：先清掉该文档的历史残片，避免重复消息产生重复向量
        vectorStore.deleteByDocId(doc.getDocId());
        vectorStore.insertChunks(rows);
        bm25Index.indexRows(rows);
        audit.publish(ImportAuditStatus.EMBEDDED, task.getOwnerId(), task.getTraceId(), taskId,
                task.getKbId(), "入库完成：Milvus+BM25 写入 " + rows.size() + " 片",
                System.currentTimeMillis() - start);

        grantPermission(doc.getDocId(), task.getOwnerId());
        registerDedup(doc, texts, text);

        doc.setChunkCount(kept.size());
        doc.setStatus("PROCESSED");
        documentRepository.save(doc);

        LocalDateTime now = LocalDateTime.now();
        task.setStatus(ImportTaskStatus.SUCCESS);
        task.setChunkDone(kept.size());
        task.setChunkTotal(chunks.size());
        task.setDocId(doc.getDocId());
        task.setErrorType(null);
        task.setErrorMsg(null);
        task.setUpdatedAt(now);
        task.setFinishedAt(now);
        taskRepository.save(task);
        audit.publish(ImportAuditStatus.SUCCESS, task.getOwnerId(), task.getTraceId(), taskId,
                task.getKbId(), "导入成功 docId=" + doc.getDocId() + " 分片=" + kept.size(),
                System.currentTimeMillis() - start);
        log.info("[KbImport] 导入成功 taskId={} docId={} chunks={} 折叠={} 耗时={}ms",
                taskId, doc.getDocId(), kept.size(), folded, System.currentTimeMillis() - start);
        invalidateCache(task.getKbId(), doc.getDocId());
        return ImportResult.success();
    }

    /**
     * P20：导入成功 → 该文档关联的检索缓存全部失效（门禁②）。
     *
     * @param kbId  知识库空间
     * @param docId 文档 ID
     */
    private void invalidateCache(String kbId, long docId) {
        if (cacheInvalidationPublisher == null || kbId == null || kbId.isBlank()) {
            return;
        }
        try {
            cacheInvalidationPublisher.publishDoc(kbId, docId, "IMPORT_SUCCESS", "kb-import");
        } catch (Exception e) {
            log.warn("[RetrievalCache] 导入成功失效发布失败（不影响导入） docId={} err={}", docId, e.getMessage());
        }
    }

    /** 失败分流：重试 / 死信 / 直接失败。 */
    private ImportResult fail(KbImportTaskEntity task, ImportTaskMessage message, Exception error, long start) {
        Long taskId = task.getId();
        int attempt = Math.max(0, message.attempt());
        boolean retryable = classifier.retryable(error);
        String errorType = classifier.errorType(error);
        String errorMsg = classifier.describe(error);
        long cost = System.currentTimeMillis() - start;
        markDocFailed(task);
        task.setErrorType(errorType);
        task.setErrorMsg(errorMsg);
        task.setUpdatedAt(LocalDateTime.now());

        if (retryable && props.isDeadLetterEnabled() && retryPolicy.canRetry(attempt)) {
            int next = attempt + 1;
            long backoff = retryPolicy.backoffMillis(next);
            task.setStatus(ImportTaskStatus.UPLOADED);
            task.setRetryCount(next);
            taskRepository.save(task);
            audit.publish(ImportAuditStatus.RETRY, task.getOwnerId(), task.getTraceId(), taskId,
                    task.getKbId(), "第 " + next + " 次重试将在 " + backoff + "ms 后进行：" + errorMsg, cost);
            log.warn("[KbImport] 可重试失败 taskId={} attempt={} type={} {}ms 后重试: {}",
                    taskId, attempt, errorType, backoff, errorMsg);
            return ImportResult.retry(backoff, errorType);
        }
        if (retryable && props.isDeadLetterEnabled()) {
            task.setStatus(ImportTaskStatus.DEAD);
            task.setRetryCount(attempt);
            task.setFinishedAt(LocalDateTime.now());
            taskRepository.save(task);
            audit.publish(ImportAuditStatus.DEAD, task.getOwnerId(), task.getTraceId(), taskId,
                    task.getKbId(), "重试耗尽转入死信：" + errorMsg, cost);
            log.error("[KbImport] 重试耗尽 taskId={} attempts={} 转入死信: {}", taskId, attempt, errorMsg);
            return ImportResult.dead(errorType);
        }
        task.setStatus(ImportTaskStatus.FAILED);
        task.setRetryCount(attempt);
        task.setFinishedAt(LocalDateTime.now());
        taskRepository.save(task);
        audit.publish(ImportAuditStatus.FAILED, task.getOwnerId(), task.getTraceId(), taskId,
                task.getKbId(), (retryable ? "死信开关关闭，不再重试：" : "不可重试失败：") + errorMsg, cost);
        log.error("[KbImport] 导入失败 taskId={} retryable={} type={}: {}",
                taskId, retryable, errorType, errorMsg);
        return ImportResult.failed(errorType);
    }

    /** 解析 MinIO 中的源文件；解析异常一律不可重试（文件损坏/格式非法）。 */
    private String parse(KbImportTaskEntity task) {
        String text;
        try (InputStream in = minioClient.getObject(GetObjectArgs.builder()
                .bucket(minioProperties.getBucket()).object(task.getObjectName()).build())) {
            text = parser.parseToString(in, task.getFilename());
        } catch (Exception e) {
            throw new ImportNonRetryableException("PARSE_FAILED", "解析失败: " + e.getMessage(), e);
        }
        if (text == null || text.isBlank()) {
            throw new ImportNonRetryableException("PARSE_EMPTY", "提取文本为空");
        }
        return text;
    }

    /** P9 折叠（开关关闭时按原顺序重新编号）。 */
    private List<IngestDedupService.FoldedChunk> fold(List<String> chunks) {
        if (dedup != null && dedup.enabled()) {
            return dedup.foldChunks(chunks).chunks();
        }
        List<IngestDedupService.FoldedChunk> kept = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            kept.add(new IngestDedupService.FoldedChunk(i, chunks.get(i)));
        }
        return kept;
    }

    /** P9 登记（复用 hash + 切片 hash 登记册）。 */
    private void registerDedup(DocEntity doc, List<String> texts, String text) {
        if (dedup == null || !dedup.enabled()) {
            return;
        }
        List<String> chunkHashes = new ArrayList<>(texts.size());
        for (String t : texts) {
            chunkHashes.add(dedup.chunkHash(t));
        }
        dedup.register(doc.getDocId(), doc.getOwnerId(), dedup.documentHash(text), chunkHashes);
    }

    /** 隐式授权 owner（幂等：已存在则跳过）。 */
    private void grantPermission(Long docId, String userId) {
        if (permissionRepository.existsByDocIdAndUserId(docId, userId)) {
            return;
        }
        DocPermissionEntity p = new DocPermissionEntity();
        p.setDocId(docId);
        p.setUserId(userId);
        permissionRepository.save(p);
    }

    /** 取或创建文档行（重试时复用同一 docId，避免产生多份文档）。 */
    private DocEntity ensureDoc(KbImportTaskEntity task) {
        if (task.getDocId() != null) {
            DocEntity existing = documentRepository.findById(task.getDocId()).orElse(null);
            if (existing != null) {
                existing.setStatus("PROCESSING");
                // P18：覆盖上传/回滚时源对象可能被替换（如快照物化路径），以任务对象为准
                if (task.getObjectName() != null) {
                    existing.setFilePath(task.getObjectName());
                }
                if (existing.getKbId() == null || existing.getKbId().isBlank()) {
                    existing.setKbId(task.getKbId());
                }
                if (existing.getCurrentVersion() == null) {
                    existing.setCurrentVersion(1);
                }
                if (existing.getCleanState() == null) {
                    existing.setCleanState("CLEAN");
                }
                return documentRepository.save(existing);
            }
        }
        DocEntity doc = new DocEntity();
        doc.setTitle(task.getTitle());
        doc.setFilename(task.getFilename());
        doc.setFilePath(task.getObjectName());
        doc.setOwnerId(task.getOwnerId());
        doc.setKbId(task.getKbId());
        doc.setCleanState("CLEAN");
        doc.setCurrentVersion(1);
        doc.setStatus("PROCESSING");
        doc.setChunkCount(0);
        doc.setCreatedAt(LocalDateTime.now());
        doc = documentRepository.save(doc);
        task.setDocId(doc.getDocId());
        task.setUpdatedAt(LocalDateTime.now());
        taskRepository.save(task);
        return doc;
    }

    /** 失败时把文档置 FAILED（不影响已存在文档的历史状态说明）。 */
    private void markDocFailed(KbImportTaskEntity task) {
        if (task.getDocId() == null) {
            return;
        }
        documentRepository.findById(task.getDocId()).ifPresent(doc -> {
            doc.setStatus("FAILED");
            documentRepository.save(doc);
        });
    }

    /** 状态推进。 */
    private void markStatus(KbImportTaskEntity task, ImportTaskStatus status, long start) {
        task.setStatus(status);
        task.setUpdatedAt(LocalDateTime.now());
        taskRepository.save(task);
        log.info("[KbImport] 任务状态 taskId={} -> {} ({}ms)", task.getId(), status,
                System.currentTimeMillis() - start);
    }

}
