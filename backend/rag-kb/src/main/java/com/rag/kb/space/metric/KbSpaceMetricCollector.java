package com.rag.kb.space.metric;

import com.rag.common.repository.DocumentRepository;
import com.rag.kb.repository.KbImportTaskRepository;
import com.rag.rag.config.MinioProperties;
import io.minio.ListObjectsArgs;
import io.minio.MinioClient;
import io.minio.Result;
import io.minio.messages.Item;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * ============================================================================
 * 空间指标采集 KbSpaceMetricCollector（P19）
 * ----------------------------------------------------------------------------
 * 聚合三处指标（门禁③要求与 Milvus/MinIO 对齐）：
 *   文档数：documents WHERE kb_id=? AND deleted_at IS NULL          （MySQL）
 *   分片数：SUM(chunk_count) 同上（与 Milvus 中该空间向量行数一致）
 *   存储量：MinIO 前缀 kb/{kbId}/ 的对象大小之和（含快照/回收站源文件）
 * MinIO 异常时回退 kb_import_task.file_size 汇总，绝不因指标失败阻断配额校验。
 * ============================================================================
 */
@Component
public class KbSpaceMetricCollector {

    private static final Logger log = LoggerFactory.getLogger(KbSpaceMetricCollector.class);

    /** MinIO 对象前缀（P17 导入对象名 kb/{kbId}/{taskId}/{filename}）。 */
    public static final String OBJECT_PREFIX = "kb/";

    private final DocumentRepository documentRepository;

    private final ObjectProvider<MinioClient> minioProvider;

    private final MinioProperties minioProperties;

    private final ObjectProvider<KbImportTaskRepository> taskRepositoryProvider;

    /**
     * Spring 构造注入。
     *
     * @param documentRepository   文档仓库
     * @param minioProvider        MinIO 客户端（可能不存在）
     * @param minioProperties      MinIO 配置
     * @param taskRepositoryProvider 导入任务仓库（存储回退）
     */
    public KbSpaceMetricCollector(DocumentRepository documentRepository,
                                  ObjectProvider<MinioClient> minioProvider,
                                  MinioProperties minioProperties,
                                  ObjectProvider<KbImportTaskRepository> taskRepositoryProvider) {
        this.documentRepository = documentRepository;
        this.minioProvider = minioProvider;
        this.minioProperties = minioProperties;
        this.taskRepositoryProvider = taskRepositoryProvider;
    }

    /**
     * 采集空间用量。
     *
     * @param kbId 空间 ID
     * @return 用量快照
     */
    public KbSpaceUsage collect(String kbId) {
        long documents = documentRepository.countByKbIdAndDeletedAtIsNull(kbId);
        long chunks = documentRepository.sumChunkCountByKbId(kbId);
        Storage storage = storageOf(kbId);
        return new KbSpaceUsage(kbId, documents, chunks, storage.bytes(), storage.source());
    }

    /**
     * MinIO 前缀存储量（失败回退任务表）。
     *
     * @param kbId 空间 ID
     * @return 存储字节 + 来源
     */
    public Storage storageOf(String kbId) {
        MinioClient client = minioProvider.getIfAvailable();
        if (client != null) {
            String prefix = OBJECT_PREFIX + kbId + "/";
            long total = 0L;
            try {
                Iterable<Result<Item>> results = client.listObjects(ListObjectsArgs.builder()
                        .bucket(minioProperties.getBucket())
                        .prefix(prefix)
                        .recursive(true)
                        .build());
                for (Result<Item> result : results) {
                    Item item = result.get();
                    total += Math.max(0L, item.size());
                }
                return new Storage(total, "minio");
            } catch (Exception e) {
                log.warn("[KbSpaceMetric] MinIO 统计失败，回退任务表 file_size kbId={}: {}", kbId, e.getMessage());
            }
        }
        KbImportTaskRepository taskRepository = taskRepositoryProvider.getIfAvailable();
        if (taskRepository != null) {
            return new Storage(taskRepository.sumFileSizeByKbId(kbId), "task-fallback");
        }
        return new Storage(0L, "none");
    }

    /**
     * 存储量结果。
     *
     * @param bytes  字节数
     * @param source 来源
     */
    public record Storage(long bytes, String source) {
    }
}
