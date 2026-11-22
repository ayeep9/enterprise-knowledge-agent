package com.rag.kb.recycle;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.entity.DocEntity;
import com.rag.common.repository.DocumentRepository;
import com.rag.kb.config.RecycleProperties;
import com.rag.kb.entity.KbDocSnapshotEntity;
import com.rag.kb.recycle.audit.RecycleAuditPublisher;
import com.rag.kb.recycle.dto.SnapshotVO;
import com.rag.kb.repository.KbDocSnapshotRepository;
import com.rag.rag.config.MinioProperties;
import io.minio.CopyObjectArgs;
import io.minio.CopySource;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.StatObjectResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 * 文档版本快照服务 KbDocSnapshotService（P18）
 * ----------------------------------------------------------------------------
 * 设计要点：
 *   1. 只快照「源文件对象」，不复制向量；快照对象放在独立路径
 *      kb/{kbId}/{docId}/snapshots/v{version}-{epochMillis}/{filename}，绝不覆盖源文件；
 *   2. 回滚时把快照对象复制成新的源对象
 *      kb/{kbId}/{docId}/rollback/v{version}-{ts}/{filename}，再交给 P17 导入流水线
 *      做一次增量向量化（同 docId 覆盖，Milvus 先删后插）；
 *   3. 单文档快照数量受 ai.kb.recycle.max-snapshots 限制，超出删最旧（对象 + 行）；
 *   4. 开关 ai.kb.recycle.snapshot-enabled 关闭时 capture 返回 null，回滚拒绝。
 * ============================================================================
 */
@Slf4j
@Service
public class KbDocSnapshotService {

    private final KbDocSnapshotRepository snapshotRepository;
    private final DocumentRepository documentRepository;
    private final MinioClient minioClient;
    private final MinioProperties minioProperties;
    private final RecycleProperties properties;
    private final RecycleAuditPublisher auditPublisher;

    public KbDocSnapshotService(KbDocSnapshotRepository snapshotRepository,
                                DocumentRepository documentRepository,
                                MinioClient minioClient,
                                MinioProperties minioProperties,
                                RecycleProperties properties,
                                RecycleAuditPublisher auditPublisher) {
        this.snapshotRepository = snapshotRepository;
        this.documentRepository = documentRepository;
        this.minioClient = minioClient;
        this.minioProperties = minioProperties;
        this.properties = properties;
        this.auditPublisher = auditPublisher;
    }

    /** 快照能力是否开启。 */
    public boolean enabled() {
        return properties.isEnabled() && properties.isSnapshotEnabled();
    }

    /**
     * 为文档当前源文件生成一份快照（覆盖上传 / 回滚前调用）。
     *
     * @param doc     文档实体（currentVersion 会被推进）
     * @param reason  原因：OVERWRITE / ROLLBACK
     * @param user    操作人
     * @param traceId 链路 ID
     * @return 快照视图；能力关闭或无源文件时返回 null
     */
    public SnapshotVO capture(DocEntity doc, String reason, String user, String traceId) {
        if (!enabled() || doc == null) {
            return null;
        }
        String source = doc.getFilePath();
        if (source == null || source.isBlank()) {
            log.warn("[KbSnapshot] 文档无源文件路径，跳过快照 docId={}", doc.getDocId());
            return null;
        }
        long start = System.currentTimeMillis();
        String kbId = resolveKbId(doc);
        int version = nextVersion(doc);
        String objectName = "kb/" + sanitize(kbId) + "/" + doc.getDocId() + "/snapshots/v" + version
                + "-" + System.currentTimeMillis() + "/" + safeFilename(doc.getFilename());
        try {
            minioClient.copyObject(CopyObjectArgs.builder()
                    .bucket(minioProperties.getBucket())
                    .object(objectName)
                    .source(CopySource.builder()
                            .bucket(minioProperties.getBucket())
                            .object(source)
                            .build())
                    .build());
        } catch (Exception e) {
            log.warn("[KbSnapshot] 快照复制失败 docId={} source={} err={}", doc.getDocId(), source, e.toString());
            throw new BizException(ErrorCode.DOC_UPLOAD_FAILED, "版本快照生成失败: " + e.getMessage());
        }

        KbDocSnapshotEntity entity = new KbDocSnapshotEntity();
        entity.setDocId(doc.getDocId());
        entity.setKbId(kbId);
        entity.setVersion(version);
        entity.setObjectName(objectName);
        entity.setFilename(doc.getFilename());
        entity.setFileSize(fileSizeOf(doc, objectName, 0L));
        entity.setContentType(null);
        entity.setReason(reason);
        entity.setCreatedBy(user);
        entity.setCreatedAt(LocalDateTime.now());
        snapshotRepository.save(entity);

        doc.setKbId(kbId);
        doc.setCurrentVersion(version + 1);
        documentRepository.save(doc);

        int trimmed = trim(doc.getDocId());
        auditPublisher.publish(com.rag.agent.toolkit.audit.ImportAuditStatus.SNAPSHOT_CREATED,
                user, traceId, kbId, doc.getDocId(),
                "reason=" + reason + ",version=" + version + ",object=" + objectName + ",trimmed=" + trimmed,
                System.currentTimeMillis() - start);
        log.info("[KbSnapshot] 快照生成完成 docId={} version={} object={} trimmed={}",
                doc.getDocId(), version, objectName, trimmed);
        return SnapshotVO.from(entity);
    }

    /** 某文档的快照列表（版本倒序）。 */
    public List<SnapshotVO> list(Long docId) {
        List<KbDocSnapshotEntity> rows = snapshotRepository.findByDocIdOrderByVersionDesc(docId);
        List<SnapshotVO> result = new ArrayList<>(rows.size());
        for (KbDocSnapshotEntity row : rows) {
            result.add(SnapshotVO.from(row));
        }
        return result;
    }

    /** 某文档快照数量。 */
    public long count(Long docId) {
        return snapshotRepository.countByDocId(docId);
    }

    /**
     * 把指定快照复制为新的源对象，并把文档 filePath 指向它（等待导入流水线重新向量化）。
     *
     * @param doc        文档实体
     * @param snapshotId 快照 ID
     * @param user       操作人
     * @return 物化结果（新对象名/文件名/大小/版本）
     */
    public Materialized materialize(DocEntity doc, Long snapshotId, String user) {
        if (!enabled()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "版本快照能力已关闭");
        }
        KbDocSnapshotEntity snapshot = snapshotRepository.findBySnapshotIdAndDocId(snapshotId, doc.getDocId())
                .orElseThrow(() -> new BizException(ErrorCode.BAD_REQUEST, "快照不存在: " + snapshotId));
        String bucket = minioProperties.getBucket();
        long size;
        try {
            StatObjectResponse stat = minioClient.statObject(StatObjectArgs.builder()
                    .bucket(bucket).object(snapshot.getObjectName()).build());
            size = stat.size();
        } catch (Exception e) {
            log.warn("[KbSnapshot] 快照对象不存在 docId={} snapshotId={} err={}", doc.getDocId(), snapshotId, e.toString());
            throw new BizException(ErrorCode.DOC_NOT_FOUND, "快照文件已丢失: " + snapshot.getObjectName());
        }

        String kbId = resolveKbId(doc);
        String filename = snapshot.getFilename() == null ? doc.getFilename() : snapshot.getFilename();
        String objectName = "kb/" + sanitize(kbId) + "/" + doc.getDocId() + "/rollback/v" + snapshot.getVersion()
                + "-" + System.currentTimeMillis() + "/" + safeFilename(filename);
        try {
            minioClient.copyObject(CopyObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectName)
                    .source(CopySource.builder()
                            .bucket(bucket)
                            .object(snapshot.getObjectName())
                            .build())
                    .build());
        } catch (Exception e) {
            log.warn("[KbSnapshot] 回滚复制失败 docId={} snapshotId={} err={}", doc.getDocId(), snapshotId, e.toString());
            throw new BizException(ErrorCode.DOC_UPLOAD_FAILED, "快照回滚复制失败: " + e.getMessage());
        }

        doc.setKbId(kbId);
        doc.setFilename(filename);
        doc.setFilePath(objectName);
        int next = Math.max(doc.getCurrentVersion() == null ? 1 : doc.getCurrentVersion(), snapshot.getVersion() + 1);
        doc.setCurrentVersion(next);
        documentRepository.save(doc);
        log.info("[KbSnapshot] 快照物化完成 docId={} snapshotId={} version={} object={} operator={}",
                doc.getDocId(), snapshotId, snapshot.getVersion(), objectName, user);
        return new Materialized(objectName, filename, snapshot.getContentType(), size, snapshot.getVersion());
    }

    /**
     * 删除某文档的全部快照（硬删时调用）：先删 MinIO 对象，再删行。
     *
     * @param docId 文档 ID
     * @return 删除的快照条数
     */
    public int purgeAll(Long docId) {
        List<KbDocSnapshotEntity> rows = snapshotRepository.findByDocId(docId);
        for (KbDocSnapshotEntity row : rows) {
            removeObjectQuietly(row.getObjectName());
        }
        if (!rows.isEmpty()) {
            snapshotRepository.deleteAll(rows);
        }
        log.info("[KbSnapshot] 快照清理完成 docId={} removed={}", docId, rows.size());
        return rows.size();
    }

    /** 超出上限时删除最旧快照（对象 + 行），返回删除条数。 */
    private int trim(Long docId) {
        int keep = properties.effectiveMaxSnapshots();
        List<KbDocSnapshotEntity> rows = snapshotRepository.findByDocIdOrderByVersionDesc(docId);
        if (rows.size() <= keep) {
            return 0;
        }
        int removed = 0;
        for (int i = keep; i < rows.size(); i++) {
            KbDocSnapshotEntity old = rows.get(i);
            removeObjectQuietly(old.getObjectName());
            snapshotRepository.delete(old);
            removed++;
        }
        return removed;
    }

    private void removeObjectQuietly(String objectName) {
        if (objectName == null || objectName.isBlank()) {
            return;
        }
        try {
            minioClient.removeObject(RemoveObjectArgs.builder()
                    .bucket(minioProperties.getBucket()).object(objectName).build());
        } catch (Exception e) {
            log.warn("[KbSnapshot] 快照对象删除失败（忽略，留待人工清理） object={} err={}", objectName, e.toString());
        }
    }

    private int nextVersion(DocEntity doc) {
        int base = doc.getCurrentVersion() == null ? 1 : doc.getCurrentVersion();
        return snapshotRepository.findFirstByDocIdOrderByVersionDesc(doc.getDocId())
                .map(latest -> Math.max(base, latest.getVersion() + 1))
                .orElse(base);
    }

    private long fileSizeOf(DocEntity doc, String objectName, long fallback) {
        try {
            return minioClient.statObject(StatObjectArgs.builder()
                    .bucket(minioProperties.getBucket()).object(objectName).build()).size();
        } catch (Exception e) {
            return fallback;
        }
    }

    private String resolveKbId(DocEntity doc) {
        if (doc.getKbId() != null && !doc.getKbId().isBlank()) {
            return doc.getKbId();
        }
        return "kb-" + (doc.getOwnerId() == null ? "unknown" : doc.getOwnerId());
    }

    private String sanitize(String value) {
        return value == null ? "unknown" : value.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private String safeFilename(String filename) {
        String name = (filename == null || filename.isBlank()) ? "file.bin" : filename;
        String cleaned = name.replaceAll("[^A-Za-z0-9._-]", "_");
        return cleaned.length() > 80 ? cleaned.substring(cleaned.length() - 80) : cleaned;
    }

    /**
     * 快照物化结果（供调用方提交导入任务）。
     *
     * @param objectName  新的源对象名
     * @param filename    文件名
     * @param contentType 内容类型
     * @param fileSize    文件大小
     * @param version     快照版本
     */
    public record Materialized(String objectName, String filename, String contentType, long fileSize, int version) {
    }
}
