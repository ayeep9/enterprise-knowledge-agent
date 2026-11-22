package com.rag.kb.retrieval.cache;

import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * ============================================================================
 * 缓存编解码器 RetrievalCacheCodec（P20）
 * ----------------------------------------------------------------------------
 * L2 Redis 里只存「分片元数据」紧凑串（硬约束 4：不含正文）：
 *
 *   v1|<count>|<docId>|<chunkIndex>|<titleB64Url>|<vectorScore>|<bm25Score>|<rrfScore>|<source>|<rank>;...
 *
 * 选自定义紧凑编码而非 JSON 的理由：
 *   1. 单条记录 <= 80 字节，100 条结果 < 8KB，Redis 带宽/内存友好；
 *   2. 不引入 Jackson 反序列化任意类型的安全面（与 P17 MQ 信任策略一致）；
 *   3. 解析失败可整体丢弃（缓存是尽力而为，不抛错、不影响检索）。
 * ============================================================================
 */
@Slf4j
public final class RetrievalCacheCodec {

    /** 编码版本。 */
    public static final String VERSION = "v1";

    /** 字段分隔符。 */
    private static final String FIELD = "|";

    /** 记录分隔符。 */
    private static final String RECORD = ";";

    /** 工具类禁止实例化。 */
    private RetrievalCacheCodec() {
    }

    /**
     * 编码分片元数据列表。
     *
     * @param entries 元数据（null/空返回 null，表示不值得写缓存）
     * @return 紧凑串
     */
    public static String encode(List<RetrievalCacheEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder(entries.size() * 48);
        sb.append(VERSION).append(FIELD).append(entries.size());
        for (RetrievalCacheEntry e : entries) {
            sb.append(RECORD)
                    .append(e.docId()).append(FIELD)
                    .append(e.chunkIndex()).append(FIELD)
                    .append(Base64.getUrlEncoder().withoutPadding()
                            .encodeToString((e.title() == null ? "" : e.title()).getBytes(StandardCharsets.UTF_8)))
                    .append(FIELD).append(e.vectorScore()).append(FIELD)
                    .append(e.bm25Score()).append(FIELD)
                    .append(e.rrfScore()).append(FIELD)
                    .append(e.source() == null ? "" : e.source()).append(FIELD)
                    .append(e.rank());
        }
        return sb.toString();
    }

    /**
     * 解码（任何异常/版本不符都返回空列表，缓存失败不影响检索）。
     *
     * @param raw 紧凑串
     * @return 元数据列表
     */
    public static List<RetrievalCacheEntry> decode(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            String[] blocks = raw.split(RECORD);
            if (blocks.length < 2) {
                return List.of();
            }
            String[] head = blocks[0].split("\\|");
            if (head.length < 2 || !VERSION.equals(head[0])) {
                return List.of();
            }
            int count = Integer.parseInt(head[1]);
            List<RetrievalCacheEntry> out = new ArrayList<>(Math.max(0, count));
            for (int i = 1; i < blocks.length; i++) {
                String[] f = blocks[i].split("\\|", -1);
                if (f.length < 8) {
                    continue;
                }
                String title = new String(Base64.getUrlDecoder().decode(f[2]), StandardCharsets.UTF_8);
                out.add(new RetrievalCacheEntry(
                        Long.parseLong(f[0]), Integer.parseInt(f[1]), title,
                        Double.parseDouble(f[3]), Double.parseDouble(f[4]), Double.parseDouble(f[5]),
                        f[6], Integer.parseInt(f[7].isEmpty() ? "0" : f[7])));
            }
            return out;
        } catch (Exception e) {
            log.warn("[RetrievalCache] 缓存数据解析失败，按未命中处理: {}", e.getMessage());
            return List.of();
        }
    }
}
