package com.rag.kb.mining;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.rag.common.tenant.SensitiveMasker;
import com.rag.common.tenant.TenantContext;
import com.rag.kb.entity.RetrievalSampleEntity;
import com.rag.kb.repository.RetrievalSampleRepository;
import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * ============================================================================
 * SFT 数据集导出 DatasetExporter（P29 交付物 3）
 * ----------------------------------------------------------------------------
 * 输出 OpenAI messages 格式 JSONL（system/user/assistant），每条样本一行：
 *   - assistant 内容 = 融合结果最高分片段正文（正例）；
 *   - metadata.negative = 融合结果最低分且正文非空的片段（负例，用于偏好/SFT 对比）；
 *   - metadata 携带 strategySig / experimentSig / expId / version / traceId，
 *     可离线复现当时检索上下文（P21/P22/P23 签名体系）。
 * 同时输出 CSV 清单（样本 × 正负例 × 批次），可按 exportBatchId 回查；
 * 导出后把 batchId 回写样本 mining 表，报表可列出最近批次与条数。
 * ============================================================================
 */
@Slf4j
public class DatasetExporter {

    private static final DateTimeFormatter BATCH_TS = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    private final ObjectMapper mapper;

    private final MiningProperties properties;

    private final RetrievalSampleRepository repository;

    public DatasetExporter(ObjectMapper mapper, MiningProperties properties,
                           RetrievalSampleRepository repository) {
        this.mapper = mapper;
        this.properties = properties;
        this.repository = repository;
    }

    /** 导出结果：正文内容 + 哈希 + 回写样本 ID。 */
    public record ExportResult(String batchId, String format, int rows, String content, String sha256,
                               List<Long> sampleIds, LocalDateTime exportedAt) {
    }

    /**
     * 导出单空间难例样本（优先已挖出标签的样本；无标签时导出窗口内全部样本）。
     *
     * @param kbId    空间
     * @param samples 候选样本（调用方已按窗口/上限过滤）
     * @param format  jsonl / csv
     * @return 导出结果
     */
    public ExportResult export(String kbId, List<RetrievalSampleEntity> samples, String format) {
        String batchId = "batch-" + LocalDateTime.now().format(BATCH_TS) + "-"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 6);
        LocalDateTime now = LocalDateTime.now();
        String fmt = format == null ? "jsonl" : format.toLowerCase(Locale.ROOT);
        int maxRows = properties.effectiveExportMaxRows();
        // P30：导出文件自动带 tenant_id，且按当前租户脱敏开关对正文做掩码。
        String tenantId = TenantContext.currentTenant();
        List<RetrievalSampleEntity> ordered = new ArrayList<>(samples);
        ordered.sort(Comparator.comparing(RetrievalSampleEntity::getSampleId));
        List<String> lines = new ArrayList<>();
        List<String> csvLines = new ArrayList<>();
        List<Long> exported = new ArrayList<>();
        csvLines.add("sampleId,query,kbId,tenantId,expId,version,strategySig,experimentSig,traceId,miningLabel,"
                + "miningLevel,positiveDocId,positiveChunkIndex,negativeDocId,negativeChunkIndex,exportBatchId,exportedAt");

        for (RetrievalSampleEntity sample : ordered) {
            if (exported.size() >= maxRows) {
                break;
            }
            List<SampleJson.Chunk> fused = SampleJson.parseFused(mapper, sample.getFusedJson());
            if (fused.isEmpty()) {
                continue;
            }
            SampleJson.Chunk positive = fused.stream()
                    .filter(c -> c.content() != null && !c.content().isBlank())
                    .max(Comparator.comparingDouble(SampleJson.Chunk::score))
                    .orElse(null);
            if (positive == null) {
                continue;
            }
            SampleJson.Chunk negative = fused.stream()
                    .filter(c -> c.content() != null && !c.content().isBlank())
                    .filter(c -> !sameChunk(c, positive))
                    .min(Comparator.comparingDouble(SampleJson.Chunk::score))
                    .orElse(null);
            if ("csv".equals(fmt)) {
                csvLines.add(csvRow(sample, positive, negative, batchId, now, tenantId));
            } else {
                lines.add(jsonLine(sample, positive, negative, tenantId));
            }
            exported.add(sample.getSampleId());
        }

        String content;
        if ("csv".equals(fmt)) {
            content = String.join("\n", csvLines) + "\n";
        } else {
            content = lines.isEmpty() ? "" : String.join("\n", lines) + "\n";
        }
        // 回写导出批次（幂等：同一批样本共享 batchId，报表按批次回查）
        if (!exported.isEmpty()) {
            List<RetrievalSampleEntity> touched = repository.findBySampleIdIn(exported);
            touched.forEach(s -> s.setExportBatchId(batchId));
            repository.saveAll(touched);
        }
        String sha = sha256(content);
        log.info("[Mining] 导出完成 kbId={} format={} rows={} batchId={} sha256={}",
                kbId, fmt, exported.size(), batchId, sha);
        return new ExportResult(batchId, fmt, exported.size(), content, sha, exported, now);
    }

    private String jsonLine(RetrievalSampleEntity sample, SampleJson.Chunk positive, SampleJson.Chunk negative,
                            String tenantId) {
        ObjectNode root = mapper.createObjectNode();
        ArrayNode messages = root.putArray("messages");
        messages.addObject().put("role", "system").put("content", properties.getExportSystemPrompt());
        messages.addObject().put("role", "user").put("content", SensitiveMasker.maskIfEnabled(sample.getQueryText()));
        messages.addObject().put("role", "assistant").put("content", SensitiveMasker.maskIfEnabled(positive.content()));
        ObjectNode meta = root.putObject("metadata");
        meta.put("kbId", sample.getKbId());
        meta.put("tenantId", tenantId);
        meta.put("sampleId", sample.getSampleId());
        meta.put("expId", sample.getExpId());
        meta.put("version", sample.getVersion());
        meta.put("strategySig", sample.getStrategySig());
        meta.put("experimentSig", sample.getExperimentSig());
        meta.put("traceId", sample.getTraceId());
        meta.put("hardCaseType", sample.getMiningLabel());
        meta.put("hardCaseLevel", sample.getMiningLevel());
        meta.set("positive", chunkNode(positive));
        if (negative == null) {
            meta.putNull("negative");
        } else {
            meta.set("negative", chunkNode(negative));
        }
        return root.toString();
    }

    private ObjectNode chunkNode(SampleJson.Chunk chunk) {
        ObjectNode node = mapper.createObjectNode();
        node.put("docId", chunk.docId());
        node.put("chunkIndex", chunk.chunkIndex());
        node.put("title", chunk.title());
        node.put("score", chunk.score());
        if (chunk.content() != null) {
            node.put("content", SensitiveMasker.maskIfEnabled(chunk.content().length() > 2000
                    ? chunk.content().substring(0, 2000) : chunk.content()));
        }
        return node;
    }

    private String csvRow(RetrievalSampleEntity s, SampleJson.Chunk p, SampleJson.Chunk n,
                          String batchId, LocalDateTime now, String tenantId) {
        return String.join(",",
                str(s.getSampleId()), esc(SensitiveMasker.maskIfEnabled(s.getQueryText())), esc(s.getKbId()),
                esc(tenantId), esc(s.getExpId()),
                esc(s.getVersion()), esc(s.getStrategySig()), esc(s.getExperimentSig()), esc(s.getTraceId()),
                esc(s.getMiningLabel()), esc(s.getMiningLevel()),
                str(p.docId()), str(p.chunkIndex()),
                str(n == null ? null : n.docId()), str(n == null ? null : n.chunkIndex()),
                str(batchId), now.toString());
    }

    private static boolean sameChunk(SampleJson.Chunk a, SampleJson.Chunk b) {
        return java.util.Objects.equals(a.docId(), b.docId())
                && java.util.Objects.equals(a.chunkIndex(), b.chunkIndex());
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String esc(String value) {
        if (value == null) {
            return "";
        }
        String v = value.replace("\"", "\"\"");
        if (v.contains(",") || v.contains("\n") || v.contains("\r")) {
            return "\"" + v + "\"";
        }
        return v;
    }

    private static String sha256(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return "unavailable";
        }
    }
}
