package com.rag.kb.recycle;

import com.rag.agent.toolkit.audit.ImportAuditStatus;
import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.entity.DocEntity;
import com.rag.common.repository.DocumentRepository;
import com.rag.kb.config.RecycleProperties;
import com.rag.kb.entity.ImportTaskStatus;
import com.rag.kb.index.DualIndexCleaner;
import com.rag.kb.pipeline.KbImportPipelineService;
import com.rag.kb.pipeline.aspect.KbSpaceGuard;
import com.rag.kb.recycle.aspect.RequireKbDocOwner;
import com.rag.kb.recycle.audit.RecycleAuditPublisher;
import com.rag.kb.recycle.dto.RecycleItemVO;
import com.rag.kb.repository.KbImportTaskRepository;
import com.rag.kb.repository.KbDocSnapshotRepository;
import com.rag.kb.retrieval.cache.event.CacheInvalidationPublisher;
import com.rag.kb.space.KbQuotaService;
import com.rag.kb.space.aspect.RequireKbRole;
import com.rag.kb.space.rbac.KbRole;
import com.rag.rag.doc.DocService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.Resource;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ============================================================================
 * 知识库文档回收站服务 KbDocRecycleService（P18）
 * ----------------------------------------------------------------------------
 * 职责：
 *   1. 软删除（移入回收站）/ 恢复 / 彻底删除（硬删）；
 *   2. 版本快照（覆盖上传前生成、快照列表、回滚到指定版本并触发增量向量化）；
 *   3. 双索引原子清理：硬删必须 Milvus + BM25 成对成功，失败标 CLEAN_FAILED 可重试；
 *   4. 回收站 TTL 分批硬删 / CLEAN_FAILED 批量重试（供 KbRecycleCleanJob 调用）；
 *   5. 全链路审计（kb-recycle 工具名，含 kbId/docId/traceId）。
 *
 * 语义说明（与门禁②的差异，见 ADR-11）：
 *   软删除复用 P3 {@link DocService#softDelete}，其实现为「软删即清 Milvus+BM25」，
 *   比「软删仅标记」更严格：软删后检索自然不再命中；清理异常时此处补记 CLEAN_FAILED
 *   并提供 clean-retry 入口，等价达成「索引不残留脏数据」的目标。
 * ============================================================================
 */
@Slf4j
@Service
public class KbDocRecycleService {

    /** 清理状态：索引已一致。 */
    public static final String CLEAN = "CLEAN";
    /** 清理状态：索引清理失败，待重试。 */
    public static final String CLEAN_FAILED = "CLEAN_FAILED";
    /** 定时清理分布式锁 key。 */
    public static final String CLEAN_LOCK_KEY = "rag:lock:kb:recycle:clean";

    private final RecycleProperties properties;
    private final DocumentRepository documentRepository;
    private final KbImportTaskRepository taskRepository;
    private final KbDocSnapshotService snapshotService;
    private final KbDocSnapshotRepository snapshotRepository;
    private final DualIndexCleaner indexCleaner;
    private final KbSpaceGuard spaceGuard;
    private final RecycleAuditPublisher auditPublisher;
    private final DocService docService;
    private final KbImportPipelineService importPipeline;

    /** P19：空间配额服务（可选注入，缺失时不做配额校验，保持 P18 行为）。 */
    private KbQuotaService quotaService;

    /** P20：检索缓存失效发布器（可选注入，缺失时跳过失效，不阻断业务）。 */
    private CacheInvalidationPublisher cacheInvalidationPublisher;

    private final AtomicLong purgedTotal = new AtomicLong();
    private final AtomicLong cleanRetryTotal = new AtomicLong();
    private final AtomicLong cleanFailedTotal = new AtomicLong();
    private volatile long lastRunAt;
    private volatile int lastBatch;

    public KbDocRecycleService(RecycleProperties properties,
                               DocumentRepository documentRepository,
                               KbImportTaskRepository taskRepository,
                               KbDocSnapshotService snapshotService,
                               KbDocSnapshotRepository snapshotRepository,
                               DualIndexCleaner indexCleaner,
                               KbSpaceGuard spaceGuard,
                               RecycleAuditPublisher auditPublisher,
                               DocService docService,
                               KbImportPipelineService importPipeline) {
        this.properties = properties;
        this.documentRepository = documentRepository;
        this.taskRepository = taskRepository;
        this.snapshotService = snapshotService;
        this.snapshotRepository = snapshotRepository;
        this.indexCleaner = indexCleaner;
        this.spaceGuard = spaceGuard;
        this.auditPublisher = auditPublisher;
        this.docService = docService;
        this.importPipeline = importPipeline;
    }

    /** 回收站能力是否开启。 */
    public boolean enabled() {
        return properties.isEnabled();
    }

    // ==========================================================================
    // 回收站列表 / 软删 / 恢复 / 硬删 / 清理重试
    // ==========================================================================

    /**
     * 回收站列表：按知识库空间隔离；普通用户仅看自己的文档，ADMIN 可看空间内全部。
     *
     * @param kbId   知识库空间（空则回退个人默认空间）
     * @param userId 操作人
     * @param page   页码（0 起）
     * @param size   每页条数
     * @return 回收站文档列表
     */
    public List<RecycleItemVO> list(String kbId, String userId, int page, int size) {
        ensureEnabled();
        String space = spaceGuard.resolveKbId(kbId, userId);
        int pageNo = Math.max(0, page);
        int pageSize = Math.max(1, Math.min(properties.effectiveMaxBatch(), size));
        PageRequest pageable = PageRequest.of(pageNo, pageSize);
        List<DocEntity> rows;
        if (spaceGuard.isAdmin(userId)) {
            rows = documentRepository.findByKbIdAndDeletedAtIsNotNullOrderByDeletedAtDesc(space, pageable);
        } else {
            rows = documentRepository.findByOwnerIdAndKbIdAndDeletedAtIsNotNullOrderByDeletedAtDesc(
                    userId, space, pageable);
        }
        List<RecycleItemVO> result = new ArrayList<>(rows.size());
        for (DocEntity row : rows) {
            result.add(RecycleItemVO.from(row));
        }
        return result;
    }

    /**
     * 回收站列表总数（与 {@link #list} 同口径）。
     *
     * @param kbId   知识库空间
     * @param userId 操作人
     * @return 总数
     */
    public long count(String kbId, String userId) {
        ensureEnabled();
        String space = spaceGuard.resolveKbId(kbId, userId);
        return spaceGuard.isAdmin(userId)
                ? documentRepository.countByKbIdAndDeletedAtIsNotNull(space)
                : documentRepository.countByOwnerIdAndKbIdAndDeletedAtIsNotNull(userId, space);
    }

    /**
     * P19：配额服务 setter 注入（保持 P18 的 10 参构造器与既有单测不变）。
     *
     * @param quotaService 空间配额服务
     */
    @Autowired(required = false)
    public void setKbQuotaService(KbQuotaService quotaService) {
        this.quotaService = quotaService;
    }

    /**
     * P20：缓存失效发布器 setter 注入（保持 P18/P19 构造器签名与既有单测不变）。
     *
     * @param publisher 缓存失效发布器
     */
    @Autowired(required = false)
    public void setCacheInvalidationPublisher(CacheInvalidationPublisher publisher) {
        this.cacheInvalidationPublisher = publisher;
    }

    /**
     * P20：文档级检索缓存失效（软删/恢复/硬删/覆盖/回滚 → 该文档关联 key 全部失效）。
     *
     * @param kbId   知识库空间
     * @param docId  文档 ID
     * @param reason 失效原因（进日志与 MQ 事件）
     */
    private void invalidateCache(String kbId, long docId, String reason) {
        if (cacheInvalidationPublisher == null || kbId == null || kbId.isBlank()) {
            return;
        }
        try {
            cacheInvalidationPublisher.publishDoc(kbId, docId, reason, "kb-recycle");
        } catch (Exception e) {
            log.warn("[RetrievalCache] 文档级失效发布失败（不影响业务） docId={} err={}", docId, e.getMessage());
        }
    }

    /**
     * 软删除：文档移入回收站（同时清理 Milvus/BM25，检索立即不命中）。
     *
     * @param docId  文档 ID
     * @param kbId   知识库空间
     * @param userId 操作人
     * @return 回收站项
     */
    @RequireKbDocOwner
    @RequireKbRole(value = KbRole.ADMIN, write = true, action = "文档软删除")
    public RecycleItemVO softDelete(Long docId, String kbId, String userId) {
        ensureEnabled();
        DocEntity doc = mustGet(docId);
        String space = resolveSpace(doc, kbId, userId);
        backfillKb(doc, space);
        if (doc.getDeletedAt() != null) {
            log.info("[KbRecycle] 文档已在回收站，幂等返回 docId={}", docId);
            return RecycleItemVO.from(doc);
        }
        ensureNotProcessing(doc);
        long start = System.currentTimeMillis();
        String traceId = traceId("recycle", docId);
        try {
            docService.softDelete(docId, doc.getOwnerId());
        } catch (Throwable e) {
            markCleanFailed(doc, "软删清理失败: " + e.getMessage());
            auditPublisher.publish(ImportAuditStatus.CLEAN_FAILED, userId, traceId, space, docId,
                    "软删清理失败: " + e.getMessage(), System.currentTimeMillis() - start);
            throw e instanceof BizException biz ? biz
                    : new BizException(ErrorCode.DOC_SOFT_DELETE_FAILED, e.getMessage());
        }
        DocEntity latest = mustGet(docId);
        latest.setKbId(space);
        markClean(latest);
        auditPublisher.publish(ImportAuditStatus.RECYCLED, userId, traceId, space, docId,
                "title=" + latest.getTitle() + ",chunks=" + latest.getChunkCount(),
                System.currentTimeMillis() - start);
        log.info("[KbRecycle] 文档已移入回收站 docId={} kbId={} operator={}", docId, space, userId);
        invalidateCache(space, docId, "DOC_RECYCLED");
        return RecycleItemVO.from(latest);
    }

    /**
     * 恢复：从回收站恢复文档（回读 MinIO 源文件 → 重嵌 → 重插 Milvus/BM25）。
     *
     * @param docId  文档 ID
     * @param kbId   知识库空间
     * @param userId 操作人
     * @return 恢复后的回收站项（deletedAt 为空）
     */
    @RequireKbDocOwner
    @RequireKbRole(value = KbRole.ADMIN, write = true, action = "文档恢复")
    public RecycleItemVO restore(Long docId, String kbId, String userId) {
        ensureEnabled();
        DocEntity doc = mustGet(docId);
        if (doc.getDeletedAt() == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "文档不在回收站中: " + docId);
        }
        ensureNotProcessing(doc);
        String space = resolveSpace(doc, kbId, userId);
        long start = System.currentTimeMillis();
        String traceId = traceId("restore", docId);
        if (quotaService != null) {
            quotaService.checkCanAdd(space, 1, 0, 0L, userId, traceId);
        }
        try {
            docService.restore(docId, doc.getOwnerId());
        } catch (Throwable e) {
            auditPublisher.publish(ImportAuditStatus.CLEAN_FAILED, userId, traceId, space, docId,
                    "恢复失败: " + e.getMessage(), System.currentTimeMillis() - start);
            throw e instanceof BizException biz ? biz
                    : new BizException(ErrorCode.DOC_RESTORE_FAILED, e.getMessage());
        }
        DocEntity latest = mustGet(docId);
        latest.setKbId(space);
        markClean(latest);
        auditPublisher.publish(ImportAuditStatus.RESTORED, userId, traceId, space, docId,
                "title=" + latest.getTitle() + ",chunks=" + latest.getChunkCount(),
                System.currentTimeMillis() - start);
        log.info("[KbRecycle] 文档已从回收站恢复 docId={} kbId={} operator={}", docId, space, userId);
        invalidateCache(space, docId, "DOC_RESTORED");
        return RecycleItemVO.from(latest);
    }

    /**
     * 彻底删除（硬删）：双索引成对清理成功后才删元数据与源文件。
     *
     * @param docId  文档 ID
     * @param kbId   知识库空间
     * @param userId 操作人
     * @return 删除摘要
     */
    @RequireKbDocOwner
    @RequireKbRole(value = KbRole.ADMIN, write = true, action = "文档彻底删除")
    public Map<String, Object> purge(Long docId, String kbId, String userId) {
        ensureEnabled();
        DocEntity doc = mustGet(docId);
        if (doc.getDeletedAt() == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "请先将文档移入回收站再彻底删除: " + docId);
        }
        ensureNotProcessing(doc);
        String space = resolveSpace(doc, kbId, userId);
        long start = System.currentTimeMillis();
        String traceId = traceId("purge", docId);
        Map<String, Object> result = purgeInternal(doc, userId, traceId, space, start);
        result.put("operator", userId);
        return result;
    }

    /**
     * 清理重试：对 CLEAN_FAILED 文档重试双索引清理（不删除元数据）。
     *
     * @param docId  文档 ID
     * @param kbId   知识库空间
     * @param userId 操作人
     * @return 最新回收站项
     */
    @RequireKbDocOwner
    @RequireKbRole(value = KbRole.ADMIN, write = true, action = "索引清理重试")
    public RecycleItemVO cleanRetry(Long docId, String kbId, String userId) {
        ensureEnabled();
        DocEntity doc = mustGet(docId);
        String space = resolveSpace(doc, kbId, userId);
        if (CLEAN.equalsIgnoreCase(doc.getCleanState())) {
            log.info("[KbRecycle] 文档索引已一致，无需重试 docId={}", docId);
            return RecycleItemVO.from(doc);
        }
        long start = System.currentTimeMillis();
        String traceId = traceId("clean-retry", docId);
        DualIndexCleaner.CleanResult clean = indexCleaner.clean(docId);
        cleanRetryTotal.incrementAndGet();
        if (!clean.ok()) {
            markCleanFailed(doc, clean.error());
            auditPublisher.publish(ImportAuditStatus.CLEAN_FAILED, userId, traceId, space, docId,
                    clean.error(), System.currentTimeMillis() - start);
            throw new BizException(ErrorCode.DOC_PURGE_FAILED, clean.error());
        }
        markClean(doc);
        auditPublisher.publish(ImportAuditStatus.CLEAN_RETRY, userId, traceId, space, docId,
                "索引清理重试成功", System.currentTimeMillis() - start);
        log.info("[KbRecycle] 索引清理重试成功 docId={} operator={}", docId, userId);
        return RecycleItemVO.from(doc);
    }

    // ==========================================================================
    // 版本快照：覆盖上传 / 快照列表 / 回滚
    // ==========================================================================

    /**
     * 覆盖上传：先为当前版本生成快照，再提交 P17 导入任务（同 docId 覆盖向量）。
     *
     * @param docId  文档 ID
     * @param kbId   知识库空间
     * @param userId 操作人
     * @param file   新文件
     * @return 快照与任务信息
     */
    @RequireKbDocOwner
    @RequireKbRole(value = KbRole.EDITOR, write = true, action = "文档覆盖上传")
    public Map<String, Object> overwrite(Long docId, String kbId, String userId, MultipartFile file) {
        ensureEnabled();
        if (!snapshotService.enabled()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "版本快照能力已关闭（ai.kb.recycle.snapshot-enabled=false）");
        }
        if (file == null || file.isEmpty()) {
            throw new BizException(ErrorCode.FILE_EMPTY);
        }
        DocEntity doc = mustGet(docId);
        if (doc.getDeletedAt() != null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "文档在回收站中，请先恢复再覆盖上传: " + docId);
        }
        ensureNotProcessing(doc);
        String space = resolveSpace(doc, kbId, userId);
        String traceId = traceId("overwrite", docId);
        var snapshot = snapshotService.capture(doc, "OVERWRITE", userId, traceId);
        var task = importPipeline.reimport(file, space, doc.getTitle(), userId, docId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("docId", docId);
        result.put("kbId", space);
        result.put("snapshot", snapshot);
        result.put("task", task);
        result.put("traceId", traceId);
        log.info("[KbRecycle] 覆盖上传已提交 docId={} snapshotId={} taskId={}",
                docId, snapshot == null ? null : snapshot.getSnapshotId(), task == null ? null : task.taskId());
        invalidateCache(space, docId, "DOC_OVERWRITE");
        return result;
    }

    /**
     * 快照列表。
     *
     * @param docId  文档 ID
     * @param userId 操作人（权限由切面校验）
     * @return 快照列表
     */
    @RequireKbDocOwner
    @RequireKbRole(value = KbRole.READER, write = false, action = "查看版本快照")
    public List<com.rag.kb.recycle.dto.SnapshotVO> snapshots(Long docId, String userId) {
        ensureEnabled();
        return snapshotService.list(docId);
    }

    /**
     * 回滚到指定快照：先快照当前版本，再物化目标快照为源文件并提交增量向量化。
     *
     * @param docId      文档 ID
     * @param kbId       知识库空间
     * @param snapshotId 目标快照 ID
     * @param userId     操作人
     * @return 回滚摘要
     */
    @RequireKbDocOwner
    @RequireKbRole(value = KbRole.EDITOR, write = true, action = "版本回滚")
    public Map<String, Object> rollback(Long docId, String kbId, Long snapshotId, String userId) {
        ensureEnabled();
        if (!snapshotService.enabled()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "版本快照能力已关闭（ai.kb.recycle.snapshot-enabled=false）");
        }
        DocEntity doc = mustGet(docId);
        if (doc.getDeletedAt() != null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "文档在回收站中，请先恢复再回滚: " + docId);
        }
        ensureNotProcessing(doc);
        String space = resolveSpace(doc, kbId, userId);
        String traceId = traceId("rollback", docId);
        var current = snapshotService.capture(doc, "ROLLBACK", userId, traceId);
        var materialized = snapshotService.materialize(doc, snapshotId, userId);
        var task = importPipeline.submitExisting(space, materialized.objectName(), materialized.filename(),
                materialized.contentType(), materialized.fileSize(), doc.getTitle(), userId, docId, traceId);
        auditPublisher.publish(ImportAuditStatus.SNAPSHOT_ROLLBACK, userId, traceId, space, docId,
                "snapshotId=" + snapshotId + ",version=" + materialized.version()
                        + ",object=" + materialized.objectName(), 0L);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("docId", docId);
        result.put("kbId", space);
        result.put("snapshotId", snapshotId);
        result.put("version", materialized.version());
        result.put("currentSnapshot", current);
        result.put("task", task);
        result.put("traceId", traceId);
        log.info("[KbRecycle] 版本回滚已提交 docId={} snapshotId={} version={} taskId={}",
                docId, snapshotId, materialized.version(), task == null ? null : task.taskId());
        invalidateCache(space, docId, "DOC_ROLLBACK");
        return result;
    }

    // ==========================================================================
    // 定时清理：TTL 硬删 + CLEAN_FAILED 重试
    // ==========================================================================

    /**
     * 过期回收站分批硬删（KbRecycleCleanJob 调用）。
     *
     * @return 成功硬删条数
     */
    public int purgeExpiredBatch() {
        if (!properties.isEnabled() || !properties.isCleanEnabled()) {
            return 0;
        }
        LocalDateTime cutoff = LocalDateTime.now().minusSeconds(properties.effectiveTtlSeconds());
        List<DocEntity> expired = documentRepository.findByDeletedAtIsNotNullAndDeletedAtBeforeOrderByDeletedAtAsc(
                cutoff, PageRequest.of(0, properties.effectiveMaxBatch()));
        int done = 0;
        for (DocEntity doc : expired) {
            try {
                purgeInternal(doc, "system", traceId("ttl-purge", doc.getDocId()), doc.getKbId(), System.currentTimeMillis());
                done++;
            } catch (Throwable e) {
                log.warn("[KbRecycle] TTL 硬删失败（保留待下轮/人工处理） docId={} err={}",
                        doc.getDocId(), e.toString());
            }
        }
        lastRunAt = System.currentTimeMillis();
        lastBatch = expired.size();
        if (!expired.isEmpty()) {
            log.info("[KbRecycle] TTL 清理一轮完成 到期={} 成功={}", expired.size(), done);
        }
        return done;
    }

    /**
     * CLEAN_FAILED 分批重试（KbRecycleCleanJob 调用）。
     *
     * @return 修复成功的条数
     */
    public int retryCleanBatch() {
        if (!properties.isEnabled() || !properties.isCleanEnabled()) {
            return 0;
        }
        List<DocEntity> failed = documentRepository.findByCleanStateAndDeletedAtIsNotNull(
                CLEAN_FAILED, PageRequest.of(0, properties.effectiveMaxBatch()));
        int fixed = 0;
        for (DocEntity doc : failed) {
            try {
                DualIndexCleaner.CleanResult clean = indexCleaner.clean(doc.getDocId());
                cleanRetryTotal.incrementAndGet();
                if (clean.ok()) {
                    markClean(doc);
                    auditPublisher.publish(ImportAuditStatus.CLEAN_RETRY, "system",
                            traceId("clean-retry", doc.getDocId()), doc.getKbId(), doc.getDocId(),
                            "定时任务索引清理重试成功", 0L);
                    fixed++;
                } else {
                    markCleanFailed(doc, clean.error());
                }
            } catch (Throwable e) {
                log.warn("[KbRecycle] 定时索引清理重试异常 docId={} err={}", doc.getDocId(), e.toString());
            }
        }
        if (!failed.isEmpty()) {
            log.info("[KbRecycle] CLEAN_FAILED 重试一轮完成 待重试={} 修复={}", failed.size(), fixed);
        }
        return fixed;
    }

    /** 运行状态（含计数与调度信息）。 */
    public Map<String, Object> status() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("enabled", properties.isEnabled());
        status.put("snapshotEnabled", properties.isSnapshotEnabled());
        status.put("ttlSeconds", properties.effectiveTtlSeconds());
        status.put("cleanEnabled", properties.isCleanEnabled());
        status.put("cleanFixedDelayMs", properties.effectiveCleanFixedDelayMs());
        status.put("maxBatch", properties.effectiveMaxBatch());
        status.put("maxSnapshots", properties.effectiveMaxSnapshots());
        status.put("lockKey", CLEAN_LOCK_KEY);
        status.put("toolName", RecycleAuditPublisher.TOOL_NAME);
        status.put("recycledTotal", documentRepository.countByDeletedAtIsNotNull());
        status.put("cleanFailedTotal", documentRepository.countByCleanState(CLEAN_FAILED));
        status.put("purgedTotal", purgedTotal.get());
        status.put("cleanRetryTotal", cleanRetryTotal.get());
        status.put("cleanFailedEvents", cleanFailedTotal.get());
        status.put("lastRunAt", lastRunAt);
        status.put("lastBatch", lastBatch);
        return status;
    }

    // ==========================================================================
    // 内部实现
    // ==========================================================================

    /** 硬删内部流程：双索引成对清理 → 快照清理 → 元数据/源文件清理 → 审计。 */
    private Map<String, Object> purgeInternal(DocEntity doc, String user, String traceId, String kbId, long start) {
        long docId = doc.getDocId();
        DualIndexCleaner.CleanResult clean = indexCleaner.clean(docId);
        if (!clean.ok()) {
            markCleanFailed(doc, clean.error());
            cleanFailedTotal.incrementAndGet();
            auditPublisher.publish(ImportAuditStatus.CLEAN_FAILED, user, traceId, kbId, docId,
                    clean.error(), System.currentTimeMillis() - start);
            throw new BizException(ErrorCode.DOC_PURGE_FAILED, clean.error());
        }
        int snapshots = snapshotService.purgeAll(docId);
        try {
            docService.purge(docId, null);
        } catch (Throwable e) {
            markCleanFailed(doc, "元数据清理失败: " + e.getMessage());
            auditPublisher.publish(ImportAuditStatus.CLEAN_FAILED, user, traceId, kbId, docId,
                    "元数据清理失败: " + e.getMessage(), System.currentTimeMillis() - start);
            throw e instanceof BizException biz ? biz
                    : new BizException(ErrorCode.DOC_PURGE_FAILED, e.getMessage());
        }
        purgedTotal.incrementAndGet();
        auditPublisher.publish(ImportAuditStatus.PURGED, user, traceId, kbId, docId,
                "title=" + doc.getTitle() + ",snapshots=" + snapshots,
                System.currentTimeMillis() - start);
        log.info("[KbRecycle] 文档已彻底删除 docId={} kbId={} snapshots={} operator={}",
                docId, kbId, snapshots, user);
        invalidateCache(kbId, docId, "DOC_PURGED");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("docId", docId);
        result.put("kbId", kbId);
        result.put("snapshotsRemoved", snapshots);
        result.put("traceId", traceId);
        return result;
    }

    /** 导入中（PROCESSING 或存在活跃导入任务）禁止删除/覆盖/回滚。 */
    private void ensureNotProcessing(DocEntity doc) {
        boolean processing = "PROCESSING".equalsIgnoreCase(doc.getStatus());
        if (!processing) {
            processing = !taskRepository.findByDocIdAndStatusIn(doc.getDocId(), ImportTaskStatus.ACTIVE).isEmpty();
        }
        if (processing) {
            throw new BizException(ErrorCode.BAD_REQUEST, "文档正在导入/向量化中，禁止操作: " + doc.getDocId());
        }
    }

    /** 解析并校验空间：文档已有 kbId 时必须与请求空间一致（跨库拦截在切面已完成，这里兜底）。 */
    private String resolveSpace(DocEntity doc, String kbId, String userId) {
        String requested = spaceGuard.resolveKbId(kbId, userId);
        String actual = (doc.getKbId() == null || doc.getKbId().isBlank())
                ? "kb-" + doc.getOwnerId()
                : doc.getKbId();
        if (!requested.equals(actual)) {
            throw new BizException(ErrorCode.FORBIDDEN, "跨知识库空间操作: docKbId=" + actual + ", requestKbId=" + requested);
        }
        return actual;
    }

    /** 历史文档建立 kbId 归属（P3 上传的文档没有 kb_id）。 */
    private void backfillKb(DocEntity doc, String space) {
        if (doc.getKbId() == null || doc.getKbId().isBlank()) {
            doc.setKbId(space);
            documentRepository.save(doc);
        }
    }

    private void markClean(DocEntity doc) {
        doc.setCleanState(CLEAN);
        doc.setCleanError(null);
        documentRepository.save(doc);
    }

    private void markCleanFailed(DocEntity doc, String error) {
        doc.setCleanState(CLEAN_FAILED);
        doc.setCleanError(truncate(error, 500));
        documentRepository.save(doc);
    }

    private DocEntity mustGet(Long docId) {
        return documentRepository.findById(docId)
                .orElseThrow(() -> new BizException(ErrorCode.DOC_NOT_FOUND, String.valueOf(docId)));
    }

    private void ensureEnabled() {
        if (!properties.isEnabled()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "回收站功能已关闭（ai.kb.recycle.enabled=false）");
        }
    }

    private String traceId(String action, Long docId) {
        return "kb-" + action + "-" + docId + "-" + System.currentTimeMillis();
    }

    private String truncate(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max);
    }
}
