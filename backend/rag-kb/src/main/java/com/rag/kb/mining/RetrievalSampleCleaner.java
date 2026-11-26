package com.rag.kb.mining;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.kb.entity.RetrievalSampleEntity;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * ============================================================================
 * 样本清洗流水线 RetrievalSampleCleaner（P29 交付物 1）
 * ----------------------------------------------------------------------------
 * 对 P23/P24 已落库样本做离线清洗，不新增采集通道、不改在线写入：
 *   1. query 规范化去重（小写/去标点/压缩空白；同窗口内同问句只保留首条）；
 *   2. 空问句、过短（<min-query-length）、过长（>max-query-length）过滤；
 *   3. 低质量标记：融合片段为空或全部正文为空（仍然保留给难例挖掘，
 *      因为「零召回」本身就是最重要的难例信号，不能在这里丢掉）；
 *   4. 重复分片剔除：同一 docId+chunkIndex 在 fused 中只保留最高分一条。
 * 输出为只读视图 + 统计，不修改数据库（落标签由 {@link HardCaseMiner} 负责）。
 * ============================================================================
 */
@Slf4j
public class RetrievalSampleCleaner {

    private final ObjectMapper mapper;

    private final MiningProperties properties;

    public RetrievalSampleCleaner(ObjectMapper mapper, MiningProperties properties) {
        this.mapper = mapper;
        this.properties = properties;
    }

    /** 清洗后的样本视图：低质量样本保留但打标，供挖掘器区分「无召回的难例」与「噪声」。 */
    public record CleanedSample(RetrievalSampleEntity sample, boolean lowQuality, List<String> notes) {
    }

    /** 清洗结果（统计 + 保留集）。 */
    public record CleanResult(int total, int kept, int duplicate, int emptyQuery, int tooShort, int tooLong,
                              int lowQuality, int duplicateChunks, List<CleanedSample> samples) {

        /** 低质量样本数。 */
        public int lowQualityCount() {
            return lowQuality;
        }
    }

    /**
     * 清洗一批样本。
     *
     * @param samples 原始样本（调用方已按窗口/空间过滤）
     * @return 清洗结果
     */
    public CleanResult clean(List<RetrievalSampleEntity> samples) {
        List<CleanedSample> kept = new ArrayList<>();
        Map<String, Long> seen = new LinkedHashMap<>();
        int total = 0;
        int duplicate = 0;
        int empty = 0;
        int tooShort = 0;
        int tooLong = 0;
        int lowQuality = 0;
        int duplicateChunks = 0;
        int maxLen = Math.max(8, properties.getMaxQueryLength());

        for (RetrievalSampleEntity sample : samples) {
            if (sample == null) {
                continue;
            }
            total++;
            String query = sample.getQueryText() == null ? "" : sample.getQueryText().trim();
            if (query.isBlank()) {
                empty++;
                continue;
            }
            if (query.length() < Math.max(1, properties.getMinQueryLength())) {
                tooShort++;
                continue;
            }
            if (query.length() > maxLen) {
                tooLong++;
                continue;
            }
            String key = normalize(query);
            Long first = seen.putIfAbsent(key, sample.getSampleId());
            if (first != null) {
                duplicate++;
                continue;
            }
            List<SampleJson.Chunk> fused = SampleJson.parseFused(mapper, sample.getFusedJson());
            int before = fused.size();
            List<SampleJson.Chunk> deduped = dedupeChunks(fused);
            duplicateChunks += before - deduped.size();
            boolean hasContent = deduped.stream().anyMatch(c -> c.content() != null && !c.content().isBlank());
            boolean low = deduped.isEmpty() || !hasContent;
            if (low) {
                lowQuality++;
            }
            List<String> notes = new ArrayList<>();
            if (before > deduped.size()) {
                notes.add("DUPLICATE_CHUNK_REMOVED=" + (before - deduped.size()));
            }
            if (deduped.isEmpty()) {
                notes.add("NO_FUSED_CHUNK");
            } else if (!hasContent) {
                notes.add("EMPTY_CONTENT");
            }
            kept.add(new CleanedSample(sample, low, notes));
        }
        log.info("[Mining] 清洗完成 total={} kept={} dup={} empty={} short={} long={} lowQuality={} dupChunks={}",
                total, kept.size(), duplicate, empty, tooShort, tooLong, lowQuality, duplicateChunks);
        return new CleanResult(total, kept.size(), duplicate, empty, tooShort, tooLong, lowQuality,
                duplicateChunks, kept);
    }

    /**
     * 规范化问句：小写、去首尾、压缩空白、去掉常见中英文标点（保留中文/字母/数字）。
     */
    static String normalize(String query) {
        if (query == null) {
            return "";
        }
        return query.toLowerCase(Locale.ROOT)
                .replaceAll("[\\p{Punct}\\s]+", "")
                .trim();
    }

    /** 同 docId+chunkIndex 去重，保留最高分（保持首次出现顺序）。 */
    private List<SampleJson.Chunk> dedupeChunks(List<SampleJson.Chunk> chunks) {
        Map<String, SampleJson.Chunk> best = new LinkedHashMap<>();
        for (SampleJson.Chunk c : chunks) {
            String key = (c.docId() == null ? "?" : c.docId()) + ":" + (c.chunkIndex() == null ? "?" : c.chunkIndex());
            SampleJson.Chunk old = best.get(key);
            if (old == null || c.score() > old.score()) {
                best.put(key, c);
            }
        }
        return new ArrayList<>(best.values());
    }
}
