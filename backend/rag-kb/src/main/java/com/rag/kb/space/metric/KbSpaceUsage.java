package com.rag.kb.space.metric;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 空间用量快照 KbSpaceUsage（P19）
 * ----------------------------------------------------------------------------
 * documents/chunks 来自 MySQL（documents.kb_id，未删除），与 Milvus 向量行一一对应；
 * storageBytes 来自 MinIO 前缀 kb/{kbId}/ 的真实对象大小（含快照副本/回收站源文件），
 * MinIO 不可用时回退 kb_import_task.file_size 汇总（storageSource 标注来源）。
 * ============================================================================
 *
 * @param kbId           空间 ID
 * @param documents      未删除文档数
 * @param chunks         分片总数
 * @param storageBytes   MinIO 存储字节数
 * @param storageSource  来源：minio / task-fallback / none
 */
public record KbSpaceUsage(String kbId, long documents, long chunks, long storageBytes, String storageSource) {

    /**
     * 视图化。
     *
     * @return 有序 Map
     */
    public Map<String, Object> toView() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("kbId", kbId);
        map.put("documents", documents);
        map.put("chunks", chunks);
        map.put("storageBytes", storageBytes);
        map.put("storageSource", storageSource);
        return map;
    }
}
