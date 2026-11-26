package com.rag.rag.doc;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.IdGenerator;
import com.rag.rag.config.MinioProperties;
import com.rag.rag.config.RecycleProperties;
import com.rag.common.dto.response.DocDTO;
import com.rag.common.dto.response.RecycleDTO;
import com.rag.common.entity.DocEntity;
import com.rag.common.entity.DocPermissionEntity;
import com.rag.common.entity.OutboxEntity;
import com.rag.common.repository.DocPermissionRepository;
import com.rag.common.repository.DocumentRepository;
import com.rag.common.repository.OutboxRepository;
import com.rag.rag.embedding.EmbeddingClient;
import com.rag.rag.ingest.IngestDedupService;
import com.rag.common.obs.BadCaseService;
import com.rag.rag.parser.DocParser;
import com.rag.rag.parser.TextChunker;
import com.rag.rag.retrieve.Bm25Index;
import com.rag.rag.vector.MilvusVectorStore;
import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.GetObjectArgs;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 * 文档服务 DocService（契约 §4：上传→解析→分片→Embedding→入库 全链路编排）
 * ----------------------------------------------------------------------------
 * P3 项9 改造（删除一致性）：
 *   - 高危删除不再硬删，改为「软删除 + 回收站 + 事务性发件箱」：
 *       事务内写 outbox(PENDING) + 置 documents.deleted_at
 *         → 删 Milvus 切片 + BM25 索引（检索不可见）
 *         → outbox 置 SUCCEEDED；
 *       任一步失败 → outbox FAILED + bad case + 告警日志（简化补偿）；
 *       MinIO 原文件保留（供 restore 重新索引）。
 *   - restore：deleted_at=NULL + 从 MinIO 回读原文件重新 embedding/重插 Milvus/重建 BM25；
 *   - purge：删 MinIO 对象 + MySQL 行（含权限行），不可恢复。
 *
 * P9 摄入层哈希去重（{@link IngestDedupService}，开关 rag.ingest.dedup.enabled）：
 *   - 文档级：上传前对「解析全文规范化 hash」判重，命中同 owner 存活文档则整篇跳过入库
 *     （不写 MinIO、不建 doc 行、不写 Milvus/BM25），直接返回既有文档 DTO + duplicate 标识；
 *   - chunk 级：同文档内高度一致切片折叠后再入库（foldedChunks 回执）；
 *   - 软删/彻底删/补偿链路同步取消哈希登记，保证「删除后重新上传」正常入库；
 *   - 开关关闭时本类行为与 P8 完全一致（零回归）。
 *
 * 演示代码（Demo）：
 *   - 软删失败时 outbox FAILED 仅留痕 + bad case，不自动重试；
 * 生产推荐写法（Prod）：
 *   - 定时任务每日重扫 outbox.state=FAILED，按 operation 补偿重试（attempts 退避），
 *     超过上限转人工工单；多实例清理过期文档加分布式锁。
 */
@Slf4j
@Service
public class DocService {

    /** 文档元数据仓库 */
    private final DocumentRepository docRepo;

    /** 权限仓库 */
    private final DocPermissionRepository permRepo;

    /** P3 项9：删除一致性发件箱仓库 */
    private final OutboxRepository outboxRepo;

    /** MinIO 客户端 */
    private final MinioClient minioClient;

    /** MinIO 配置 */
    private final MinioProperties minioProps;

    /** Tika 解析器 */
    private final DocParser parser;

    /** 分片器 */
    private final TextChunker chunker;

    /** Embedding 客户端 */
    private final EmbeddingClient embeddingClient;

    /** Milvus 向量存储 */
    private final MilvusVectorStore vectorStore;

    /** BM25 内存索引（P2 混合检索钩子：与 Milvus 同批切片同步建索引） */
    private final Bm25Index bm25Index;

    /** P1 项2：上传校验器（白名单 + MIME 双检 + 大小/空文件） */
    private final UploadValidator uploadValidator;

    /** P3 项9：回收站参数（保留期/自动清理开关） */
    private final RecycleProperties recycleProps;

    /** P3 项9：坏例登记（软删/恢复/彻底删除失败时留痕） */
    private final BadCaseService badCase;

    /** P9：摄入层哈希去重服务（setter 注入，保持 P8 既有构造器签名不变，单测零改动） */
    private IngestDedupService dedup;

    /** P3 项9：编程式事务模板（主流程，REQUIRED） */
    private final TransactionTemplate tx;

    /** P3 项9：发件箱状态落库模板（REQUIRES_NEW：即使外层回滚也能把 FAILED 持久化） */
    private final TransactionTemplate txRequiresNew;

    /**
     * Spring 构造注入。
     */
    public DocService(DocumentRepository docRepo,
                      DocPermissionRepository permRepo,
                      OutboxRepository outboxRepo,
                      MinioClient minioClient,
                      MinioProperties minioProps,
                      DocParser parser,
                      TextChunker chunker,
                      EmbeddingClient embeddingClient,
                      MilvusVectorStore vectorStore,
                      Bm25Index bm25Index,
                      UploadValidator uploadValidator,
                      RecycleProperties recycleProps,
                      BadCaseService badCase,
                      PlatformTransactionManager txManager) {
        this.docRepo = docRepo;
        this.permRepo = permRepo;
        this.outboxRepo = outboxRepo;
        this.minioClient = minioClient;
        this.minioProps = minioProps;
        this.parser = parser;
        this.chunker = chunker;
        this.embeddingClient = embeddingClient;
        this.vectorStore = vectorStore;
        this.bm25Index = bm25Index;
        this.uploadValidator = uploadValidator;
        this.recycleProps = recycleProps;
        this.badCase = badCase;
        this.tx = new TransactionTemplate(txManager);
        // 发件箱状态收尾必须独立事务：外部资源失败抛错后外层回滚，FAILED 记录也要落库
        this.txRequiresNew = new TransactionTemplate(txManager);
        this.txRequiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * P9：setter 注入去重服务（required=false：离线单测/无该 Bean 场景不阻断装配）。
     *
     * @param dedup 去重服务
     */
    @Autowired(required = false)
    public void setIngestDedupService(IngestDedupService dedup) {
        this.dedup = dedup;
    }

    /**
     * 启动时幂等创建 MinIO 桶 rag-docs（失败不阻断启动）。
     */
    @PostConstruct
    public void ensureBucket() {
        try {
            boolean exists = minioClient.bucketExists(BucketExistsArgs.builder()
                    .bucket(minioProps.getBucket()).build());
            if (!exists) {
                minioClient.makeBucket(MakeBucketArgs.builder()
                        .bucket(minioProps.getBucket()).build());
                log.info("[DocService] MinIO 桶创建: {}", minioProps.getBucket());
            }
        } catch (Exception e) {
            log.warn("[DocService] MinIO 建桶失败（不阻断启动）: {}", e.getMessage());
        }
    }

    /**
     * 上传并处理一个文档（同步完成全链路）。
     *
     * @param file     multipart 文件
     * @param title    标题（可空，缺省取文件名）
     * @param ownerId  上传者
     * @return 文档 DTO
     */
    public DocDTO upload(MultipartFile file, String title, String ownerId) {
        // ===== P1 项2：前置校验（空文件/超 50MB/扩展名白名单/MIME 双检）=====
        // 校验不通过直接抛业务码，不落库、不写 MinIO
        byte[] bytes = uploadValidator.validate(file);
        String filename = file.getOriginalFilename();
        // ===== P9：文档级哈希去重（在「落库 + 写 MinIO」之前拦截，避免产生同内容副本与冗余切片）=====
        String preParsedText = null;
        String docHash = null;
        if (dedupEnabled()) {
            preParsedText = parseText(bytes, filename);
            docHash = dedup.documentHash(preParsedText);
            DocEntity existing = dedup.findLiveDuplicate(docHash, ownerId);
            if (existing != null && !dedup.force()) {
                log.warn("[IngestDedup] 重复文档拦截 owner={} file={} hash={} 命中既有 docId={} (chunks={})"
                                + " —— 跳过入库：不写 MinIO / 不建文档行 / Milvus 与 BM25 不新增切片",
                        ownerId, filename, docHash, existing.getDocId(), chunkOf(existing));
                DocDTO dup = DocDTO.from(existing);
                dup.setDuplicate(true);
                dup.setDuplicateOfDocId(existing.getDocId());
                dup.setFoldedChunks(0);
                return dup;
            }
            if (existing != null) {
                log.warn("[IngestDedup] 命中重复但强制覆盖开启（{}={}），继续入库 file={} hash={} 既有 docId={}",
                        IngestDedupService.FORCE_KEY, true, filename, docHash, existing.getDocId());
            }
        }
        // 1) 落库 PROCESSING
        DocEntity doc = new DocEntity();
        doc.setTitle((title == null || title.isBlank()) ? filename : title);
        doc.setFilename(filename);
        doc.setOwnerId(ownerId);
        doc.setStatus("PROCESSING");
        doc.setChunkCount(0);
        doc.setCreatedAt(LocalDateTime.now());
        doc = docRepo.save(doc);
        Long docId = doc.getDocId();

        try {
            // 2) MinIO 存原文件（直接复用校验时读好的字节，避免流重复消费）
            String objectName = IdGenerator.objectName(filename);
            try (InputStream in = new ByteArrayInputStream(bytes)) {
                minioClient.putObject(PutObjectArgs.builder()
                        .bucket(minioProps.getBucket())
                        .object(objectName)
                        .stream(in, bytes.length, -1)
                        .contentType(file.getContentType() == null ? "application/octet-stream" : file.getContentType())
                        .build());
            }
            doc.setFilePath(objectName);

            // 3~5) 解析→分片→(P9 chunk 级去重折叠)→Embedding→Milvus+BM25（与 restore 共用同一重建逻辑）
            int folded = reindexFromMinio(doc, preParsedText, docHash);

            // 6) owner 隐式授权
            grantPermission(docId, ownerId);

            doc.setStatus("PROCESSED");
            doc.setChunkCount(chunkOf(doc));
            docRepo.save(doc);
            log.info("[DocService] 文档处理完成 docId={}, title={}, chunks={}, 去重折叠={}",
                    docId, doc.getTitle(), chunkOf(doc), folded);
            DocDTO ok = DocDTO.from(doc);
            ok.setDuplicate(false);
            ok.setFoldedChunks(folded);
            return ok;
        } catch (Exception e) {
            log.error("[DocService] 文档处理失败 docId={}", docId, e);
            doc.setStatus("FAILED");
            docRepo.save(doc);
            throw new BizException(ErrorCode.DOC_UPLOAD_FAILED, e.getMessage());
        }
    }

    /**
     * 列出用户可见（自己上传、未删除）的文档。P3 项9 起排除回收站文档。
     *
     * @param ownerId 用户 ID
     * @return 文档列表
     */
    public List<DocDTO> list(String ownerId) {
        List<DocDTO> out = new ArrayList<>();
        for (DocEntity e : docRepo.findByOwnerIdAndDeletedAtIsNullOrderByCreatedAtDesc(ownerId)) {
            out.add(DocDTO.from(e));
        }
        return out;
    }

    // ==========================================================================
    // P3 项9：软删除 / 回收站 / 彻底删除
    // ==========================================================================

    /**
     * 软删除（高危审批删除与 DELETE /api/docs/{id} 的统一入口）。
     * ------------------------------------------------------------------------
     * 事务内：写 outbox(PENDING) + 置 deleted_at → 删 Milvus/BM25 → outbox SUCCEEDED；
     * 任一外部资源失败 → outbox FAILED + bad case + 告警日志（MinIO 原文件保留）。
     *
     * @param docId   文档 ID
     * @param userId  当前用户（校验 owner）
     */
    public void softDelete(Long docId, String userId) {
        DocEntity doc = mustGetOwned(docId, userId);
        // 幂等：已在回收站直接返回（不重复写 outbox）
        if (doc.getDeletedAt() != null) {
            log.warn("[DocService] 文档已在回收站，忽略重复软删 docId={}", docId);
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        // 1) 事务内：outbox PENDING + 置软删标记（原子提交后，检索即不可见）
        OutboxEntity outbox = tx.execute(s -> {
            OutboxEntity o = new OutboxEntity();
            o.setDocId(docId);
            o.setOperation(OutboxEntity.OP_SOFT_DELETE);
            o.setState(OutboxEntity.STATE_PENDING);
            o.setAttempts(0);
            o.setCreatedAt(now);
            o.setUpdatedAt(now);
            o = outboxRepo.save(o);
            doc.setDeletedAt(now);
            doc.setDeletedBy(userId);
            doc.setDeletedReason("高危审批删除，移入回收站");
            docRepo.save(doc);
            return o;
        });
        // 2) 外部资源清理：Milvus 切片 + BM25 索引（MinIO 原文件保留供恢复）
        try {
            vectorStore.deleteByDocId(docId);
            bm25Index.removeByDocId(docId);
        } catch (Exception e) {
            // 演示代码：外部清理失败 → outbox FAILED 留痕 + bad case + 告警，不自动重试；
            // 生产推荐写法（Prod）：定时重扫 outbox FAILED 补偿重删（A2 OutboxCompensationScheduler），
            // 或事件驱动重试。A1 起改用独立错误码 DOC_SOFT_DELETE_FAILED（不再复用 DOC_UPLOAD_FAILED）。
            markFailed(outbox, e);
            badCase.recordToolError("软删除 docId=" + docId, "外部资源(Milvus/BM25)清理失败: " + e.getMessage());
            log.error("[ALERT][DocService] 软删除外部清理失败 docId={}，outbox 已置 FAILED 待补偿: {}",
                    docId, e.getMessage(), e);
            throw new BizException(ErrorCode.DOC_SOFT_DELETE_FAILED, "软删除外部资源清理失败: " + e.getMessage());
        }
        markSucceeded(outbox);
        // P9：取消哈希登记——同内容重新上传应视为新文档正常入库（回收站文档不参与判重）
        unregisterDedup(docId);
        log.info("[DocService] 文档已移入回收站 docId={}, by={}, 保留{}天", docId, userId, recycleProps.getRetentionDays());
    }

    /**
     * 回收站列表（当前用户自己上传、已软删的文档）。
     *
     * @param ownerId 当前用户
     * @param limit   分页大小
     * @param offset  偏移（0 起）
     * @return 回收站 DTO 列表 + total
     */
    public List<RecycleDTO> listRecycle(String ownerId, int limit, int offset) {
        int size = Math.max(1, Math.min(limit, 100));
        int page = Math.max(0, offset / size);
        List<RecycleDTO> out = new ArrayList<>();
        for (DocEntity e : docRepo.findByOwnerIdAndDeletedAtIsNotNullOrderByDeletedAtDesc(
                ownerId, org.springframework.data.domain.PageRequest.of(page, size))) {
            out.add(RecycleDTO.from(e));
        }
        return out;
    }

    /**
     * 回收站总数（分页 total）。
     *
     * @param ownerId 当前用户
     * @return 回收站文档数
     */
    public long countRecycle(String ownerId) {
        return docRepo.countByOwnerIdAndDeletedAtIsNotNull(ownerId);
    }

    /**
     * 恢复：deleted_at=NULL + 从 MinIO 回读原文件重新 embedding/重插 Milvus/重建 BM25。
     *
     * @param docId  文档 ID
     * @param userId 当前用户（校验 owner）
     * @return 恢复后的文档 DTO
     */
    public DocDTO restore(Long docId, String userId) {
        DocEntity doc = mustGetOwned(docId, userId);
        if (doc.getDeletedAt() == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "文档未在回收站，无需恢复: docId=" + docId);
        }
        LocalDateTime now = LocalDateTime.now();
        OutboxEntity outbox = tx.execute(s -> {
            OutboxEntity o = new OutboxEntity();
            o.setDocId(docId);
            o.setOperation(OutboxEntity.OP_RESTORE);
            o.setState(OutboxEntity.STATE_PENDING);
            o.setAttempts(0);
            o.setCreatedAt(now);
            o.setUpdatedAt(now);
            return outboxRepo.save(o);
        });
        try {
            // 1) 从 MinIO 回读原文件，重新解析→分片→embedding→Milvus+BM25
            reindexFromMinio(doc);
            // 2) 恢复可见性：清软删标记 + outbox SUCCEEDED（同事务）
            tx.executeWithoutResult(s -> {
                doc.setDeletedAt(null);
                doc.setDeletedBy(null);
                doc.setDeletedReason(null);
                docRepo.save(doc);
                outbox.setState(OutboxEntity.STATE_SUCCEEDED);
                outbox.setUpdatedAt(LocalDateTime.now());
                outboxRepo.save(outbox);
            });
        } catch (Exception e) {
            // A1：恢复失败改用独立错误码 DOC_RESTORE_FAILED（语义=回收站 reindex 链路失败）
            markFailed(outbox, e);
            badCase.recordToolError("恢复 docId=" + docId, "回收站恢复失败: " + e.getMessage());
            log.error("[ALERT][DocService] 回收站恢复失败 docId={}，outbox 已置 FAILED: {}", docId, e.getMessage(), e);
            throw new BizException(ErrorCode.DOC_RESTORE_FAILED, "恢复失败: " + e.getMessage());
        }
        log.info("[DocService] 文档已从回收站恢复 docId={}, by={}", docId, userId);
        return DocDTO.from(doc);
    }

    /**
     * 彻底删除（不可恢复）：删 MinIO 对象 + MySQL 行（含权限行）+ outbox 记 PURGE。
     *
     * @param docId  文档 ID
     * @param userId 当前用户（校验 owner；定时清理场景传 null=系统操作）
     */
    public void purge(Long docId, String userId) {
        DocEntity doc = docRepo.findById(docId)
                .orElseThrow(() -> new BizException(ErrorCode.DOC_NOT_FOUND, "docId=" + docId));
        if (userId != null && !doc.getOwnerId().equals(userId)) {
            throw new BizException(ErrorCode.FORBIDDEN, "仅 owner 可 purge");
        }
        LocalDateTime now = LocalDateTime.now();
        OutboxEntity outbox = tx.execute(s -> {
            OutboxEntity o = new OutboxEntity();
            o.setDocId(docId);
            o.setOperation(OutboxEntity.OP_PURGE);
            o.setState(OutboxEntity.STATE_PENDING);
            o.setAttempts(0);
            o.setCreatedAt(now);
            o.setUpdatedAt(now);
            return outboxRepo.save(o);
        });
        try {
            // 1) 外部资源兜底清理（软删时已清 Milvus/BM25；若 purge 非回收站文档则顺手清掉）
            try {
                vectorStore.deleteByDocId(docId);
            } catch (Exception e) {
                log.warn("[DocService] purge Milvus 删除失败 docId={}: {}", docId, e.getMessage());
            }
            bm25Index.removeByDocId(docId);
            // 2) MinIO 原文件
            if (doc.getFilePath() != null) {
                minioClient.removeObject(RemoveObjectArgs.builder()
                        .bucket(minioProps.getBucket()).object(doc.getFilePath()).build());
            }
            // 3) MySQL：权限行 + 元数据行（同事务）
            tx.executeWithoutResult(s -> {
                permRepo.deleteByDocId(docId);
                docRepo.delete(doc);
                outbox.setState(OutboxEntity.STATE_SUCCEEDED);
                outbox.setUpdatedAt(LocalDateTime.now());
                outboxRepo.save(outbox);
            });
        } catch (Exception e) {
            // A1：彻底删除失败改用独立错误码 DOC_PURGE_FAILED
            markFailed(outbox, e);
            badCase.recordToolError("purge docId=" + docId, "彻底删除失败: " + e.getMessage());
            log.error("[ALERT][DocService] 彻底删除失败 docId={}，outbox 已置 FAILED: {}", docId, e.getMessage(), e);
            throw new BizException(ErrorCode.DOC_PURGE_FAILED, "彻底删除失败: " + e.getMessage());
        }
        unregisterDedup(docId);
        log.info("[DocService] 文档已彻底删除 docId={}, by={}", docId, userId == null ? "system-auto-purge" : userId);
    }

    /**
     * P3 项9：定时任务——清理超过保留期的软删文档（系统级 purge，不分 owner）。
     *
     * @return 本次 purge 的文档数
     */
    public int purgeExpiredRecycle() {
        LocalDateTime cutoff = LocalDateTime.now().minusDays(recycleProps.getRetentionDays());
        List<DocEntity> expired = docRepo.findByDeletedAtIsNotNullAndDeletedAtBefore(cutoff);
        int purged = 0;
        for (DocEntity d : expired) {
            try {
                purge(d.getDocId(), null);
                purged++;
            } catch (Exception e) {
                // 单篇失败不影响其余过期文档（FAILED outbox 已留痕待补偿）
                log.warn("[DocService] 过期自动 purge 失败 docId={}: {}", d.getDocId(), e.getMessage());
            }
        }
        if (purged > 0) {
            log.info("[DocService] 过期回收站自动清理完成，purge {} 篇（保留期 {} 天）",
                    purged, recycleProps.getRetentionDays());
        }
        return purged;
    }

    // ==========================================================================
    // A2：发件箱补偿重扫（OutboxCompensationScheduler 调用，幂等）
    // ==========================================================================

    /**
     * A2：按 operation 幂等补偿一条 FAILED outbox。由 OutboxCompensationScheduler 调用。
     * ------------------------------------------------------------------------
     * 幂等保证（满足「执行前查状态、删 Milvus/BM25/MinIO 均可安全重复，404 视为成功」）：
     *   - SOFT_DELETE：deleteByDocId/removeByDocId 重复调用安全；deleted_at 未置才补置；
     *   - RESTORE    ：先清旧切片再 reindexFromMinio（避免重复向量），再清 deleted_at；
     *                  文档已不存在视为终态成功；
     *   - PURGE      ：Milvus/BM25 清理 + MinIO 删对象 + 权限行/元数据行删除，
     *                  文档已删除视为成功（重复 purge 安全）。
     *
     * @param outbox FAILED 发件箱记录（state/attempts 的回写由调度器负责）
     * @throws Exception 补偿仍失败（调度器捕获后 attempts++ / 达上限转人工）
     */
    public void compensate(OutboxEntity outbox) throws Exception {
        long docId = outbox.getDocId();
        switch (outbox.getOperation() == null ? "" : outbox.getOperation()) {
            case OutboxEntity.OP_SOFT_DELETE -> compensateSoftDelete(docId);
            case OutboxEntity.OP_RESTORE -> compensateRestore(docId);
            case OutboxEntity.OP_PURGE -> compensatePurge(docId);
            default -> log.warn("[DocService] compensate 未知 operation='{}' docId={}，跳过",
                    outbox.getOperation(), docId);
        }
    }

    /**
     * A2：补偿软删——确保 Milvus 切片 + BM25 条目已删，且 deleted_at 已置。
     *
     * @param docId 文档 ID
     */
    private void compensateSoftDelete(long docId) {
        // 重复删除安全：Milvus 按 doc_id 过滤删除、BM25 removeIf 均幂等
        vectorStore.deleteByDocId(docId);
        bm25Index.removeByDocId(docId);
        unregisterDedup(docId);
        // 兜底：若上次事务已写 outbox 但 documents.deleted_at 未落库（极端并发/崩溃），补置
        docRepo.findById(docId).ifPresent(d -> {
            if (d.getDeletedAt() == null) {
                d.setDeletedAt(LocalDateTime.now());
                d.setDeletedReason("补偿重扫补置软删标记");
                docRepo.save(d);
                log.warn("[DocService] compensateSoftDelete 补置 deleted_at docId={}", docId);
            }
        });
    }

    /**
     * A2：补偿恢复——先清旧切片再从 MinIO 重嵌重插，最后清 deleted_at。
     *
     * @param docId 文档 ID
     * @throws Exception reindexFromMinio 链路仍失败
     */
    private void compensateRestore(long docId) throws Exception {
        DocEntity doc = docRepo.findById(docId).orElse(null);
        if (doc == null) {
            // 文档已被 purge → 恢复无对象可做，视为终态成功（幂等）
            log.warn("[DocService] compensateRestore docId={} 已不存在（已 purge），视为成功", docId);
            return;
        }
        // 幂等关键：先删旧切片，再重嵌重插，避免 Milvus 出现重复向量、BM25 倒排重复
        try {
            vectorStore.deleteByDocId(docId);
        } catch (Exception e) {
            log.warn("[DocService] compensateRestore 清旧 Milvus 切片失败(忽略，继续重插) docId={}: {}",
                    docId, e.getMessage());
        }
        bm25Index.removeByDocId(docId);
        if (doc.getFilePath() == null) {
            throw new IllegalStateException("compensateRestore 无 MinIO file_path，无法重嵌: docId=" + docId);
        }
        reindexFromMinio(doc);
        // 恢复可见性
        doc.setDeletedAt(null);
        doc.setDeletedBy(null);
        doc.setDeletedReason(null);
        docRepo.save(doc);
    }

    /**
     * A2：补偿彻底删除——Milvus/BM25/MinIO/权限行/元数据行 全清（幂等）。
     *
     * @param docId 文档 ID
     * @throws Exception MinIO 删对象仍失败（其余删除均幂等）
     */
    private void compensatePurge(long docId) throws Exception {
        DocEntity doc = docRepo.findById(docId).orElse(null);
        // Milvus/BM25 清理（重复安全）
        try {
            vectorStore.deleteByDocId(docId);
        } catch (Exception e) {
            log.warn("[DocService] compensatePurge 清 Milvus 失败(忽略) docId={}: {}", docId, e.getMessage());
        }
        bm25Index.removeByDocId(docId);
        // MinIO 原文件（S3 语义：删不存在对象返回成功，天然幂等）
        if (doc != null && doc.getFilePath() != null) {
            minioClient.removeObject(RemoveObjectArgs.builder()
                    .bucket(minioProps.getBucket()).object(doc.getFilePath()).build());
        }
        // MySQL：权限行 + 元数据行（doc 已删则无操作）
        permRepo.deleteByDocId(docId);
        if (doc != null) {
            docRepo.delete(doc);
        }
        unregisterDedup(docId);
    }

    // ==========================================================================
    // 内部工具
    // ==========================================================================

    /**
     * 加载文档并校验 owner（不存在 → DOC_NOT_FOUND；非 owner → FORBIDDEN）。
     *
     * @param docId  文档 ID
     * @param userId 当前用户
     * @return 文档实体
     */
    private DocEntity mustGetOwned(Long docId, String userId) {
        DocEntity doc = docRepo.findById(docId)
                .orElseThrow(() -> new BizException(ErrorCode.DOC_NOT_FOUND, "docId=" + docId));
        if (!doc.getOwnerId().equals(userId)) {
            throw new BizException(ErrorCode.FORBIDDEN, "仅 owner 可操作该文档");
        }
        return doc;
    }

    /**
     * 从 MinIO 回读原文件 → Tika 解析 → 分片 → Embedding → Milvus 批量写 + BM25 索引。
     * 上传与回收站恢复共用（restore 时原文件仍在 MinIO）。
     *
     * @param doc 文档实体（file_path 必须已指向 MinIO object）
     */
    private void reindexFromMinio(DocEntity doc) throws Exception {
        reindexFromMinio(doc, null, null);
    }

    /**
     * 重建某文档的切片索引（upload / restore / 补偿恢复共用）。
     *
     * @param doc           文档实体（须已有 docId 与 filePath）
     * @param preParsedText 上传链路已解析好的全文（null=从 MinIO 回读后解析，restore 走这条）
     * @param preDocHash    上传链路已算好的全文 hash（null=此处按解析结果计算）
     * @return chunk 级去重折叠掉的切片数（0=无折叠/开关关闭）
     * @throws Exception 解析/分片/embedding/Milvus 写入失败
     */
    private int reindexFromMinio(DocEntity doc, String preParsedText, String preDocHash) throws Exception {
        Long docId = doc.getDocId();
        String text = preParsedText;
        if (text == null) {
            // Tika 解析（用 MinIO 回读流，保证解析的就是入库文件）
            try (InputStream in = minioClient.getObject(GetObjectArgs.builder()
                    .bucket(minioProps.getBucket()).object(doc.getFilePath()).build())) {
                text = parser.parseToString(in, doc.getFilename());
            }
        }
        if (text == null || text.isBlank()) {
            throw new BizException(ErrorCode.DOC_PARSE_FAILED, "提取文本为空");
        }
        // 分片
        List<String> chunks = chunker.chunk(text);
        if (chunks.isEmpty()) {
            throw new BizException(ErrorCode.DOC_PARSE_FAILED, "分片为空");
        }
        // P9：chunk 级去重折叠（同文档内重复/高度一致切片只保留第一份并重新编号）
        int folded = 0;
        List<IngestDedupService.FoldedChunk> kept;
        if (dedupEnabled()) {
            IngestDedupService.FoldResult fr = dedup.foldChunks(chunks);
            kept = fr.chunks();
            folded = fr.foldedCount();
        } else {
            kept = new ArrayList<>(chunks.size());
            for (int i = 0; i < chunks.size(); i++) {
                kept.add(new IngestDedupService.FoldedChunk(i, chunks.get(i)));
            }
        }
        if (kept.isEmpty()) {
            throw new BizException(ErrorCode.DOC_PARSE_FAILED, "分片为空（去重折叠后无剩余切片）");
        }
        List<String> texts = new ArrayList<>(kept.size());
        for (IngestDedupService.FoldedChunk c : kept) {
            texts.add(c.content());
        }
        // Embedding + Milvus 写入
        List<List<Float>> vectors = embeddingClient.embed(texts);
        List<MilvusVectorStore.ChunkRow> rows = new ArrayList<>(kept.size());
        for (int i = 0; i < kept.size(); i++) {
            rows.add(new MilvusVectorStore.ChunkRow(
                    docId, kept.get(i).chunkIndex(), texts.get(i), doc.getTitle(), vectors.get(i)));
        }
        vectorStore.insertChunks(rows);
        // BM25 索引（与 Milvus 同批；P9 起增量索引后自动落盘快照）
        bm25Index.indexRows(rows);
        doc.setChunkCount(kept.size());
        // P9：登记「文档级 hash + 实际入库切片 hash」，供后续重复上传拦截（restore 重新索引同样登记）
        if (dedupEnabled()) {
            List<String> chunkHashes = new ArrayList<>(texts.size());
            for (String t : texts) {
                chunkHashes.add(dedup.chunkHash(t));
            }
            String docHash = (preDocHash == null || preDocHash.isBlank())
                    ? dedup.documentHash(text) : preDocHash;
            dedup.register(docId, doc.getOwnerId(), docHash, chunkHashes);
        }
        if (folded > 0) {
            log.info("[IngestDedup] 文档 docId={} 切片折叠后入库 {} 片（折叠 {} 片，原始 {} 片）",
                    docId, kept.size(), folded, chunks.size());
        }
        return folded;
    }

    /**
     * P9：解析上传字节为全文（仅去重开启时前置解析，用于计算文档级 hash）。
     *
     * @param bytes    文件字节
     * @param filename 原始文件名（决定 Tika 解析器）
     * @return 全文（非空）
     */
    private String parseText(byte[] bytes, String filename) {
        try (InputStream in = new ByteArrayInputStream(bytes)) {
            String text = parser.parseToString(in, filename);
            if (text == null || text.isBlank()) {
                throw new BizException(ErrorCode.DOC_PARSE_FAILED, "提取文本为空");
            }
            return text;
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            throw new BizException(ErrorCode.DOC_PARSE_FAILED, "解析失败: " + e.getMessage());
        }
    }

    /**
     * P9：去重是否启用（无 Bean 或开关关闭都视为关闭 → 摄入链路回退 P8 行为）。
     */
    private boolean dedupEnabled() {
        return dedup != null && dedup.enabled();
    }

    /**
     * P9：取消哈希登记（软删/彻底删/补偿链路，幂等）。
     *
     * @param docId 文档 ID
     */
    private void unregisterDedup(long docId) {
        if (dedupEnabled()) {
            dedup.unregister(docId);
        }
    }

    /**
     * P29：增量重索引单文档（重切分 → 重向量化 → 旧切片下线）。
     * <p>
     * 与 restore 的区别：不改变 deleted_at，仅刷新切片；用于难例挖掘触发的知识库重建。
     * 幂等：先删 Milvus/BM25 旧切片再重插，重复调用不会产生重复向量。
     * 软删文档直接跳过（返回 0），避免把回收站内容重新索引回检索可见集。
     * </p>
     *
     * @param docId 文档 ID
     * @return 重建后的切片数；文档不存在或已软删返回 0
     * @throws IllegalStateException 解析/分片/Embedding/写入失败
     */
    public int reindexDocument(Long docId) {
        if (docId == null) {
            return 0;
        }
        DocEntity doc = docRepo.findById(docId).orElse(null);
        if (doc == null || doc.getDeletedAt() != null) {
            log.info("[DocService] P29 重索引跳过 docId={}（不存在或已软删）", docId);
            return 0;
        }
        if (doc.getFilePath() == null || doc.getFilePath().isBlank()) {
            throw new IllegalStateException("文档无 MinIO file_path，无法重索引: docId=" + docId);
        }
        try {
            vectorStore.deleteByDocId(docId);
            bm25Index.removeByDocId(docId);
            reindexFromMinio(doc);
            docRepo.save(doc);
            log.info("[DocService] P29 重索引完成 docId={} chunks={}", docId, chunkOf(doc));
            return chunkOf(doc);
        } catch (Exception e) {
            throw new IllegalStateException("重索引失败 docId=" + docId + ": " + e.getMessage(), e);
        }
    }

    /**
     * P9：从 Milvus 反查全部切片并全量重建 BM25 索引（运维脚本 /internal/bm25/rebuild 调用）。
     *
     * @return 重建后的切片数
     */
    public int rebuildBm25Index() {
        List<MilvusVectorStore.ChunkRow> rows = vectorStore.queryAllChunks();
        return bm25Index.rebuild(rows);
    }

    /** chunkCount 安全读取（upload 失败路径可能为 null）。 */
    private int chunkOf(DocEntity doc) {
        return doc.getChunkCount() == null ? 0 : doc.getChunkCount();
    }

    /**
     * outbox 置 SUCCEEDED（独立事务 REQUIRES_NEW）。
     *
     * @param outbox 发件箱记录
     */
    private void markSucceeded(OutboxEntity outbox) {
        txRequiresNew.executeWithoutResult(s -> {
            outbox.setState(OutboxEntity.STATE_SUCCEEDED);
            outbox.setUpdatedAt(LocalDateTime.now());
            outboxRepo.save(outbox);
        });
    }

    /**
     * outbox 置 FAILED（独立事务 REQUIRES_NEW：即使外层事务回滚，失败留痕也要落库）。
     *
     * @param outbox 发件箱记录
     * @param e      异常
     */
    private void markFailed(OutboxEntity outbox, Exception e) {
        try {
            txRequiresNew.executeWithoutResult(s -> {
                outbox.setState(OutboxEntity.STATE_FAILED);
                String msg = e.getMessage() == null ? e.getClass().getName() : e.getMessage();
                outbox.setErrorMsg(msg.length() > 1000 ? msg.substring(0, 1000) : msg);
                outbox.setUpdatedAt(LocalDateTime.now());
                outboxRepo.save(outbox);
            });
        } catch (Exception ex) {
            // 演示代码：FAILED 落库失败仅打日志（不能再抛，否则掩盖原始错误）
            log.error("[DocService] outbox FAILED 落库二次失败 id={}: {}", outbox.getId(), ex.getMessage());
        }
    }

    /**
     * 给用户授权某文档（幂等）。
     *
     * @param docId  文档 ID
     * @param userId 用户 ID
     */
    private void grantPermission(Long docId, String userId) {
        DocPermissionEntity p = new DocPermissionEntity();
        p.setDocId(docId);
        p.setUserId(userId);
        permRepo.save(p);
    }
}
