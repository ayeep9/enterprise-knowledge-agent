package com.rag.rag.ingest;

import com.rag.common.entity.DocEntity;
import com.rag.common.repository.DocumentRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * ============================================================================
 * P9 摄入层哈希去重服务 IngestDedupService
 * ----------------------------------------------------------------------------
 * 两级去重（硬性约束：不改动检索/分块/召回/重排业务，只在摄入链路加一层校验）：
 *   1. 文档级：解析后的全文规范化 → SHA-256；同一 owner 下命中「存活文档」则整篇跳过入库
 *      （不写 Milvus、不写 BM25、不重复占 MinIO 对象），向上游返回重复标识与既有 docId；
 *   2. chunk 级：同一文档内部，「规范化文本 hash 相同」或「字符 3-gram Jaccard ≥ 阈值」的
 *      切片折叠（去重），其余切片按 0..n-1 重新编号后入库。
 *
 * 设计要点（为什么这么做）：
 *   - 去重按 owner 隔离：权限模型是「文档级 + owner 隐式授权」，跨 owner 命中会把别人的私有
 *     文档 ID 返回给当前用户（无权限 → 检索空），因此只在同 owner 的存活文档间判重；
 *   - 存活判定查 DB（deletedAt IS NULL 且状态非 FAILED）：回收站文档不参与去重，
 *     保证「删除后重新上传」能正常入库（E2E 一次性文档用例依赖此语义）；
 *   - chunk 级只在「文档内部」折叠：跨文档折叠会让某文档的切片落在别的 doc_id 下，
 *     权限过滤后可能整篇不可见（语义破坏），因此不做跨文档折叠；
 *   - 开关关闭（rag.ingest.dedup.enabled=false）时全部方法退化为「恒不命中 + 原样返回」，
 *     摄入链路与 P8 完全一致（零回归）。
 *
 * 演示代码（Demo）：登记册用本地 TSV 文件；生产推荐写法（Prod）：DB 唯一索引 + 分布式锁，
 *   见 {@link DocHashStore} 类注释。
 */
@Slf4j
@Service
public class IngestDedupService {

    /** 去重总开关（默认 true） */
    public static final String ENABLED_KEY = "rag.ingest.dedup.enabled";

    /** 强制覆盖开关（默认 false；true=即使命中重复也重新入库） */
    public static final String FORCE_KEY = "rag.ingest.dedup.force";

    /** chunk 级「高度一致」折叠阈值（Jaccard，默认 0.98） */
    public static final String CHUNK_SIM_KEY = "rag.ingest.dedup.chunk-similarity-threshold";

    /** 字符 shingle 长度（中文按 3-gram 近似判重足够稳定） */
    private static final int SHINGLE_LEN = 3;

    private final Environment env;

    private final DocHashStore store;

    private final DocumentRepository docRepo;

    /**
     * Spring 构造注入。
     *
     * @param env     环境（实时读取开关，支持 Nacos 热刷新）
     * @param store   登记册
     * @param docRepo 文档仓库（存活校验）
     */
    public IngestDedupService(Environment env, DocHashStore store, DocumentRepository docRepo) {
        this.env = env;
        this.store = store;
        this.docRepo = docRepo;
    }

    /** 去重是否开启（默认 true）。 */
    public boolean enabled() {
        return Boolean.TRUE.equals(env.getProperty(ENABLED_KEY, Boolean.class, Boolean.TRUE));
    }

    /** 是否强制覆盖（默认 false：命中重复即跳过入库）。 */
    public boolean force() {
        return Boolean.TRUE.equals(env.getProperty(FORCE_KEY, Boolean.class, Boolean.FALSE));
    }

    /** chunk 级折叠阈值（Jaccard，钳制到 [0,1]）。 */
    public double chunkSimilarityThreshold() {
        Double v = env.getProperty(CHUNK_SIM_KEY, Double.class, 0.98d);
        double t = v == null ? 0.98d : v;
        return Math.max(0.0d, Math.min(1.0d, t));
    }

    /** 登记册当前登记文档数（/internal 状态查询用）。 */
    public int registeredDocs() {
        return store.size();
    }

    /** 登记册文件路径（/internal 状态查询用）。 */
    public String storeFile() {
        return store.file().toAbsolutePath().toString();
    }

    /**
     * 文档全文 hash：规范化（统一换行、去行尾空白、连续空行折叠）+ SHA-256。
     *
     * @param text 解析出的全文
     * @return 64 位小写十六进制；text 为空时返回空串的 hash
     */
    public String documentHash(String text) {
        return sha256(normalizeDocument(text));
    }

    /**
     * 切片文本 hash（chunk 级去重与登记用）。
     *
     * @param chunkText 切片文本
     * @return 64 位小写十六进制
     */
    public String chunkHash(String chunkText) {
        return sha256(normalizeChunk(chunkText));
    }

    /**
     * 文档级查重：命中「同 owner 的存活文档」则返回该文档实体。
     *
     * @param docHash 文档全文 hash
     * @param ownerId 上传者
     * @return 既有存活文档；无命中返回 null
     */
    public DocEntity findLiveDuplicate(String docHash, String ownerId) {
        if (!enabled() || docHash == null || docHash.isBlank()) {
            return null;
        }
        for (DocHashStore.Entry e : store.findByHash(docHash)) {
            if (ownerId != null && !ownerId.equals(e.ownerId())) {
                continue;
            }
            DocEntity doc = docRepo.findById(e.docId()).orElse(null);
            if (doc == null || doc.getDeletedAt() != null || "FAILED".equals(doc.getStatus())) {
                // 登记项陈旧（已 purge / 在回收站 / 上次处理失败）→ 清理后视为未命中
                store.unregister(e.docId());
                log.info("[IngestDedup] 清理陈旧登记 docId={}（deleted={}, status={}）",
                        e.docId(), doc != null && doc.getDeletedAt() != null,
                        doc == null ? "MISSING" : doc.getStatus());
                continue;
            }
            return doc;
        }
        return null;
    }

    /**
     * chunk 级折叠：同文档内重复/高度一致切片只保留第一份，其余折叠掉并重新编号。
     *
     * @param chunks 分片器输出的原始切片
     * @return 折叠结果（保留切片 + 折叠计数）
     */
    public FoldResult foldChunks(List<String> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return new FoldResult(List.of(), 0);
        }
        if (!enabled()) {
            List<FoldedChunk> raw = new ArrayList<>(chunks.size());
            for (int i = 0; i < chunks.size(); i++) {
                raw.add(new FoldedChunk(i, chunks.get(i)));
            }
            return new FoldResult(raw, 0);
        }
        double threshold = chunkSimilarityThreshold();
        List<FoldedChunk> kept = new ArrayList<>(chunks.size());
        List<String> keptNormalized = new ArrayList<>(chunks.size());
        Set<String> keptHashes = new HashSet<>();
        int folded = 0;
        for (String c : chunks) {
            String norm = normalizeChunk(c);
            String h = sha256(norm);
            boolean dup = keptHashes.contains(h);
            if (!dup && threshold < 1.0d) {
                for (String prev : keptNormalized) {
                    if (similarity(prev, norm) >= threshold) {
                        dup = true;
                        break;
                    }
                }
            }
            if (dup) {
                folded++;
                continue;
            }
            keptHashes.add(h);
            keptNormalized.add(norm);
            kept.add(new FoldedChunk(kept.size(), c));
        }
        if (folded > 0) {
            log.warn("[IngestDedup] chunk 级去重折叠 {} 片（原始 {} → 入库 {}，阈值 Jaccard≥{}）",
                    folded, chunks.size(), kept.size(), threshold);
        }
        return new FoldResult(kept, folded);
    }

    /**
     * 登记文档（入库成功后调用；restore 重新索引也会重新登记）。
     *
     * @param docId       文档 ID
     * @param ownerId     上传者
     * @param docHash     文档全文 hash
     * @param chunkHashes 实际入库切片的 hash 列表
     */
    public void register(long docId, String ownerId, String docHash, List<String> chunkHashes) {
        if (!enabled() || docHash == null || docHash.isBlank()) {
            return;
        }
        store.register(new DocHashStore.Entry(docId, ownerId, docHash,
                chunkHashes == null ? List.of() : List.copyOf(chunkHashes),
                LocalDateTime.now().toString()));
        log.info("[IngestDedup] 登记文档 docId={} owner={} hash={} 切片数={} 登记总量={}",
                docId, ownerId, docHash, chunkHashes == null ? 0 : chunkHashes.size(), store.size());
    }

    /**
     * 取消登记（软删 / 彻底删 / 补偿链路调用）。
     *
     * @param docId 文档 ID
     */
    public void unregister(long docId) {
        if (!enabled()) {
            return;
        }
        if (store.unregister(docId)) {
            log.info("[IngestDedup] 取消登记 docId={} 剩余登记={}", docId, store.size());
        }
    }

    // ==========================================================================
    // 规范化与相似度（包级可见，便于单测直接验证）
    // ==========================================================================

    /**
     * 文档规范化：统一换行、去行首尾空白、连续空行折叠为一行。
     *
     * @param text 原始文本
     * @return 规范化文本（null 视为空串）
     */
    static String normalizeDocument(String text) {
        if (text == null) {
            return "";
        }
        String unified = text.replace("\r\n", "\n").replace('\r', '\n');
        StringBuilder sb = new StringBuilder(unified.length());
        boolean lastBlank = false;
        for (String rawLine : unified.split("\n", -1)) {
            String line = rawLine.replaceAll("[\\t\\u00A0\\u3000 ]+$", "").trim();
            if (line.isEmpty()) {
                if (lastBlank) {
                    continue;
                }
                lastBlank = true;
            } else {
                lastBlank = false;
            }
            sb.append(line).append('\n');
        }
        return sb.toString().trim();
    }

    /**
     * 切片规范化：去掉全部空白字符（分片器会在标点/换行处切断，空白差异不应影响判重）。
     *
     * @param text 切片文本
     * @return 无空白文本
     */
    static String normalizeChunk(String text) {
        if (text == null) {
            return "";
        }
        return text.replaceAll("\\s+", "");
    }

    /**
     * 字符 3-gram Jaccard 相似度（仅用于同文档内切片近似判重）。
     *
     * @param a 已规范化文本
     * @param b 已规范化文本
     * @return 0~1
     */
    static double similarity(String a, String b) {
        if (a == null || b == null) {
            return 0.0d;
        }
        if (a.equals(b)) {
            return 1.0d;
        }
        Set<String> sa = shingles(a);
        Set<String> sb = shingles(b);
        if (sa.isEmpty() || sb.isEmpty()) {
            return 0.0d;
        }
        int inter = 0;
        for (String s : sa) {
            if (sb.contains(s)) {
                inter++;
            }
        }
        int union = sa.size() + sb.size() - inter;
        return union == 0 ? 0.0d : (double) inter / union;
    }

    private static Set<String> shingles(String s) {
        Set<String> out = new LinkedHashSet<>();
        if (s.length() <= SHINGLE_LEN) {
            out.add(s);
            return out;
        }
        for (int i = 0; i + SHINGLE_LEN <= s.length(); i++) {
            out.add(s.substring(i, i + SHINGLE_LEN));
        }
        return out;
    }

    private static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /**
     * 折叠后的切片（index 为重新编号后的 0..n-1，保证 chunk_count == 实际入库切片数）。
     *
     * @param chunkIndex 入库序号
     * @param content    切片文本
     */
    public record FoldedChunk(int chunkIndex, String content) {
    }

    /**
     * chunk 级折叠结果。
     *
     * @param chunks      保留并重新编号的切片
     * @param foldedCount 被折叠掉的切片数
     */
    public record FoldResult(List<FoldedChunk> chunks, int foldedCount) {
    }
}
