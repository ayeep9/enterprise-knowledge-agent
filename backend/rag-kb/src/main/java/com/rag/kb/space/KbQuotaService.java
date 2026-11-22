package com.rag.kb.space;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.kb.config.KbSpaceProperties;
import com.rag.kb.entity.KbSpaceQuotaEntity;
import com.rag.kb.repository.KbSpaceQuotaRepository;
import com.rag.kb.space.audit.SpaceAuditEvent;
import com.rag.kb.space.audit.SpaceAuditPublisher;
import com.rag.kb.space.metric.KbSpaceMetricCollector;
import com.rag.kb.space.metric.KbSpaceUsage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 空间配额服务 KbQuotaService（P19）
 * ----------------------------------------------------------------------------
 * 校验口径（门禁③）：
 *   文档数   documents（未删除）
 *   分片数   SUM(chunk_count)（与 Milvus 该空间向量行数一致）
 *   存储量   MinIO 前缀 kb/{kbId}/ 实际字节数（回退 kb_import_task.file_size）
 * 限额 0 表示不限；三项任一「当前+本次增量 > 限额」即拦截。
 * 拦截行为：ai.kb.space.allow-queue-when-exceeded=false（默认）→ 审计 QUOTA_EXCEEDED
 * + 抛 SPACE_QUOTA_EXCEEDED(2011)；true → 仅告警放行（由 MQ 串行排队消费）。
 * 只读用量查询不受开关影响（quota-enabled=false 时仍可查，便于回滚观察）。
 * ============================================================================
 */
@Service
public class KbQuotaService {

    private static final Logger log = LoggerFactory.getLogger(KbQuotaService.class);

    private final KbSpaceQuotaRepository quotaRepository;

    private final KbSpaceMetricCollector metrics;

    private final KbSpaceProperties properties;

    private final SpaceAuditPublisher audit;

    /**
     * Spring 构造注入。
     *
     * @param quotaRepository 配额仓库
     * @param metrics         指标采集
     * @param properties      空间配置
     * @param audit           空间审计
     */
    public KbQuotaService(KbSpaceQuotaRepository quotaRepository, KbSpaceMetricCollector metrics,
                          KbSpaceProperties properties, SpaceAuditPublisher audit) {
        this.quotaRepository = quotaRepository;
        this.metrics = metrics;
        this.properties = properties;
        this.audit = audit;
    }

    /**
     * 生效配额（无自定义行时用全局默认值）。
     *
     * @param kbId 空间 ID
     * @return 配额视图（maxDocuments/maxChunks/maxStorageBytes）
     */
    public KbSpaceQuotaEntity effectiveQuota(String kbId) {
        KbSpaceQuotaEntity stored = quotaRepository.findById(kbId).orElse(null);
        KbSpaceQuotaEntity quota = new KbSpaceQuotaEntity();
        quota.setKbId(kbId);
        quota.setMaxDocuments(stored != null && stored.getMaxDocuments() != null
                ? Math.max(0, stored.getMaxDocuments()) : properties.effectiveDefaultMaxDocuments());
        quota.setMaxChunks(stored != null && stored.getMaxChunks() != null
                ? Math.max(0, stored.getMaxChunks()) : properties.effectiveDefaultMaxChunks());
        quota.setMaxStorageBytes(stored != null && stored.getMaxStorageBytes() != null
                ? Math.max(0L, stored.getMaxStorageBytes()) : properties.effectiveDefaultMaxStorageBytes());
        quota.setUpdatedBy(stored == null ? null : stored.getUpdatedBy());
        quota.setUpdatedAt(stored == null ? null : stored.getUpdatedAt());
        return quota;
    }

    /**
     * 采集当前用量。
     *
     * @param kbId 空间 ID
     * @return 用量
     */
    public KbSpaceUsage usage(String kbId) {
        return metrics.collect(kbId);
    }

    /**
     * 写入入口配额校验（上传/恢复：门禁③）。
     *
     * @param kbId      空间 ID
     * @param addDocs   本次新增文档数
     * @param addChunks 本次新增分片数（未知填 0）
     * @param addBytes  本次新增存储字节数
     * @param userId    操作人
     * @param traceId   链路 ID
     */
    public void checkCanAdd(String kbId, int addDocs, int addChunks, long addBytes, String userId, String traceId) {
        if (!properties.isQuotaEnabled()) {
            return;
        }
        KbSpaceQuotaEntity quota = effectiveQuota(kbId);
        KbSpaceUsage usage = metrics.collect(kbId);
        String reason = exceededReason(quota, usage, addDocs, addChunks, addBytes);
        if (reason == null) {
            return;
        }
        audit.publish(SpaceAuditEvent.QUOTA_EXCEEDED, userId, traceId, kbId, null, "quota",
                reason + "；quota doc=" + quota.getMaxDocuments() + " chunk=" + quota.getMaxChunks()
                        + " storage=" + quota.getMaxStorageBytes() + "，usage doc=" + usage.documents()
                        + " chunk=" + usage.chunks() + " storage=" + usage.storageBytes());
        if (properties.isAllowQueueWhenExceeded()) {
            log.warn("[KbSpaceQuota] 配额超限但仍放行（allow-queue-when-exceeded=true）kbId={} {}", kbId, reason);
            return;
        }
        log.warn("[KbSpaceQuota] 配额超限拦截 kbId={} user={} {}", kbId, userId, reason);
        throw new BizException(ErrorCode.SPACE_QUOTA_EXCEEDED, reason);
    }

    /**
     * 配额修改（OWNER/ADMIN，审计带配额值）。
     *
     * @param kbId      空间 ID
     * @param maxDocs   文档上限（null=不变，0=不限）
     * @param maxChunks 分片上限（null=不变，0=不限）
     * @param maxBytes  存储上限（null=不变，0=不限）
     * @param operator  操作人
     * @param traceId   链路 ID
     * @return 生效配额
     */
    @Transactional
    public KbSpaceQuotaEntity update(String kbId, Integer maxDocs, Integer maxChunks, Long maxBytes,
                                     String operator, String traceId) {
        KbSpaceQuotaEntity quota = quotaRepository.findById(kbId).orElseGet(() -> {
            KbSpaceQuotaEntity fresh = new KbSpaceQuotaEntity();
            fresh.setKbId(kbId);
            fresh.setMaxDocuments(properties.effectiveDefaultMaxDocuments());
            fresh.setMaxChunks(properties.effectiveDefaultMaxChunks());
            fresh.setMaxStorageBytes(properties.effectiveDefaultMaxStorageBytes());
            return fresh;
        });
        if (maxDocs != null) {
            quota.setMaxDocuments(Math.max(0, maxDocs));
        }
        if (maxChunks != null) {
            quota.setMaxChunks(Math.max(0, maxChunks));
        }
        if (maxBytes != null) {
            quota.setMaxStorageBytes(Math.max(0L, maxBytes));
        }
        quota.setUpdatedBy(operator);
        quota.setUpdatedAt(LocalDateTime.now());
        quota = quotaRepository.save(quota);
        audit.publish(SpaceAuditEvent.QUOTA_UPDATED, operator, traceId, kbId, null, "quota",
                "配额更新 doc=" + quota.getMaxDocuments() + " chunk=" + quota.getMaxChunks()
                        + " storage=" + quota.getMaxStorageBytes());
        log.info("[KbSpaceQuota] 配额更新 kbId={} doc={} chunk={} storage={} by={}", kbId,
                quota.getMaxDocuments(), quota.getMaxChunks(), quota.getMaxStorageBytes(), operator);
        return quota;
    }

    /**
     * 配额 + 用量 + 超限标记视图（GET quota/usage）。
     *
     * @param kbId 空间 ID
     * @return 视图
     */
    public Map<String, Object> view(String kbId) {
        KbSpaceQuotaEntity quota = effectiveQuota(kbId);
        KbSpaceUsage usage = metrics.collect(kbId);
        long docLimit = quota.getMaxDocuments() == null ? 0 : quota.getMaxDocuments();
        long chunkLimit = quota.getMaxChunks() == null ? 0 : quota.getMaxChunks();
        long storageLimit = quota.getMaxStorageBytes() == null ? 0 : quota.getMaxStorageBytes();
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("kbId", kbId);
        map.put("quotaEnabled", properties.isQuotaEnabled());
        map.put("allowQueueWhenExceeded", properties.isAllowQueueWhenExceeded());
        map.put("maxDocuments", docLimit);
        map.put("maxChunks", chunkLimit);
        map.put("maxStorageBytes", storageLimit);
        map.put("documents", usage.documents());
        map.put("chunks", usage.chunks());
        map.put("storageBytes", usage.storageBytes());
        map.put("storageSource", usage.storageSource());
        map.put("documentsExceeded", docLimit > 0 && usage.documents() > docLimit);
        map.put("chunksExceeded", chunkLimit > 0 && usage.chunks() > chunkLimit);
        map.put("storageExceeded", storageLimit > 0 && usage.storageBytes() > storageLimit);
        return map;
    }

    /** 超限原因（null=未超限）。 */
    private String exceededReason(KbSpaceQuotaEntity quota, KbSpaceUsage usage,
                                  int addDocs, int addChunks, long addBytes) {
        long docLimit = quota.getMaxDocuments() == null ? 0 : quota.getMaxDocuments();
        long chunkLimit = quota.getMaxChunks() == null ? 0 : quota.getMaxChunks();
        long storageLimit = quota.getMaxStorageBytes() == null ? 0 : quota.getMaxStorageBytes();
        if (docLimit > 0 && usage.documents() + addDocs > docLimit) {
            return "空间文档数配额已满（上限 " + docLimit + "，当前 " + usage.documents() + "，本次 +" + addDocs + "）";
        }
        if (chunkLimit > 0 && usage.chunks() + addChunks > chunkLimit) {
            return "空间分片数配额已满（上限 " + chunkLimit + "，当前 " + usage.chunks() + "，本次 +" + addChunks + "）";
        }
        if (storageLimit > 0 && usage.storageBytes() + addBytes > storageLimit) {
            return "空间存储配额已满（上限 " + storageLimit + " 字节，当前 " + usage.storageBytes()
                    + "，本次 +" + addBytes + "）";
        }
        return null;
    }
}
