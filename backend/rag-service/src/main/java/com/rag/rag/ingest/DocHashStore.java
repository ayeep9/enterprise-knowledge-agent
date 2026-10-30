package com.rag.rag.ingest;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * ============================================================================
 * P9 摄入去重登记册 DocHashStore（文档级 + chunk 级哈希登记，本地文件持久化）
 * ----------------------------------------------------------------------------
 * 职责：
 *   1. 记录「文档全文 hash → docId + owner + 切片 hash 列表」的映射；
 *   2. 进程重启后从本地文件恢复，避免重启即失去去重能力（文件默认 data/ingest/doc-hashes.tsv）；
 *   3. 写入采用「临时文件 + 原子 rename」，进程异常退出不会写坏登记册。
 *
 * 为什么不落库（硬性约束：不做 Schema 变更）：
 *   documents 表无 content_hash 列，新增列/新增表都属于 Schema 变更；
 *   演示规模（百级文档）用行式 TSV 足够，且与 P9 「不新增数据库依赖」约束一致。
 * 生产推荐写法（Prod）：
 *   documents 增加 content_hash + chunk 指纹表（唯一索引兜底并发去重），
 *   并交给分布式锁（P3 已有）保证多实例同时上传同一文档只入库一次。
 *
 * 文件格式（UTF-8，Tab 分隔，首行表头）：
 *   #INGESTDEDUP	 v1	 entries=N	 at=ISO-8601
 *   docId 	 owner(base64url) 	 docHash(sha256 hex) 	 chunkHash1,chunkHash2,... 	 updatedAt
 */
@Slf4j
@Component
public class DocHashStore {

    /** 登记册开关（与去重总开关共用；关闭时完全不读写文件，行为回退 P8） */
    public static final String ENABLED_KEY = "rag.ingest.dedup.enabled";

    /** 登记册目录（默认项目根下 data/ingest） */
    public static final String DIR_KEY = "rag.ingest.dedup.dir";

    /** 登记册文件名 */
    public static final String FILE_NAME = "doc-hashes.tsv";

    /** 表头标识（格式版本） */
    private static final String HEADER_PREFIX = "#INGESTDEDUP";

    private final Environment env;

    /** docId → 登记项（唯一） */
    private final Map<Long, Entry> byDocId = new LinkedHashMap<>();

    /** 文档 hash → docId 集合（同一内容可能被多个 owner 各存一份） */
    private final Map<String, List<Long>> byHash = new HashMap<>();

    /**
     * Spring 构造注入。
     *
     * @param env 环境（实时读取 rag.ingest.dedup.* 开关与目录，支持 Nacos 热刷新）
     */
    public DocHashStore(Environment env) {
        this.env = env;
    }

    /**
     * 启动时加载登记册（关闭开关或文件不存在时跳过，不阻断启动）。
     */
    @PostConstruct
    public void init() {
        if (!enabled()) {
            log.info("[IngestDedup] 去重开关关闭（{}），登记册不加载", ENABLED_KEY);
            return;
        }
        try {
            long t0 = System.currentTimeMillis();
            int n = load();
            log.info("[IngestDedup] 登记册加载完成 文件={} 文档数={} 耗时={}ms",
                    file(), n, System.currentTimeMillis() - t0);
        } catch (Exception e) {
            log.warn("[IngestDedup] 登记册加载失败（不阻断启动，按空登记册运行）: {}", e.getMessage());
        }
    }

    /** 去重/持久化是否开启（实时读 Environment，Nacos 改开关免重启生效）。 */
    public boolean enabled() {
        return Boolean.TRUE.equals(env.getProperty(ENABLED_KEY, Boolean.class, Boolean.TRUE));
    }

    /** 登记册目录。 */
    public Path dir() {
        String d = env.getProperty(DIR_KEY, String.class, "data/ingest");
        return Path.of(d == null || d.isBlank() ? "data/ingest" : d);
    }

    /** 登记册文件路径。 */
    public Path file() {
        return dir().resolve(FILE_NAME);
    }

    /**
     * 从磁盘加载登记册（覆盖内存态）。
     *
     * @return 加载的文档数
     */
    public synchronized int load() throws IOException {
        byDocId.clear();
        byHash.clear();
        Path f = file();
        if (!Files.isRegularFile(f)) {
            log.info("[IngestDedup] 登记册文件不存在（首次运行）: {}", f.toAbsolutePath());
            return 0;
        }
        List<String> lines = Files.readAllLines(f, StandardCharsets.UTF_8);
        int ok = 0;
        int bad = 0;
        for (String line : lines) {
            if (line == null || line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] p = line.split("\t", -1);
            if (p.length < 5) {
                bad++;
                continue;
            }
            try {
                long docId = Long.parseLong(p[0].trim());
                String owner = new String(Base64.getUrlDecoder().decode(p[1]), StandardCharsets.UTF_8);
                String docHash = p[2].trim();
                List<String> chunkHashes = new ArrayList<>();
                if (!p[3].isBlank()) {
                    for (String c : p[3].split(",")) {
                        if (!c.isBlank()) {
                            chunkHashes.add(c.trim());
                        }
                    }
                }
                put(new Entry(docId, owner, docHash, List.copyOf(chunkHashes), p[4].trim()));
                ok++;
            } catch (RuntimeException e) {
                bad++;
            }
        }
        if (bad > 0) {
            log.warn("[IngestDedup] 登记册存在 {} 行无法解析已跳过（不影响其余登记项）", bad);
        }
        return ok;
    }

    /**
     * 按文档 hash 查候选登记项（不做存活校验，存活校验由 IngestDedupService 查 DB 完成）。
     *
     * @param docHash 文档全文 hash
     * @return 候选登记项（可能为空）
     */
    public synchronized List<Entry> findByHash(String docHash) {
        if (docHash == null || docHash.isBlank()) {
            return List.of();
        }
        List<Long> ids = byHash.get(docHash);
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<Entry> out = new ArrayList<>(ids.size());
        for (Long id : ids) {
            Entry e = byDocId.get(id);
            if (e != null) {
                out.add(e);
            }
        }
        return out;
    }

    /**
     * 登记（同 docId 覆盖写），并异步落盘。
     *
     * @param entry 登记项
     */
    public synchronized void register(Entry entry) {
        if (!enabled()) {
            // 开关关闭：不登记、不落盘（摄入链路完全回退 P8，内存态也不留痕）
            return;
        }
        put(entry);
        save();
    }

    /**
     * 取消登记（软删/彻底删除/补偿后调用，使同内容重新上传可以正常入库）。
     *
     * @param docId 文档 ID
     * @return 是否确实移除了登记项
     */
    public synchronized boolean unregister(long docId) {
        if (!enabled()) {
            return false;
        }
        Entry removed = remove(docId);
        if (removed == null) {
            return false;
        }
        save();
        return true;
    }

    /** 当前登记文档数。 */
    public synchronized int size() {
        return byDocId.size();
    }

    /** 登记项快照（只读，供 /internal 状态查询）。 */
    public synchronized List<Entry> entries() {
        return List.copyOf(byDocId.values());
    }

    /** 清空内存与磁盘（仅供运维/单测，业务链路不调用）。 */
    public synchronized void clearAll() {
        byDocId.clear();
        byHash.clear();
        try {
            Files.deleteIfExists(file());
        } catch (IOException e) {
            log.warn("[IngestDedup] 删除登记册失败: {}", e.getMessage());
        }
    }

    // ==========================================================================
    // 内部实现
    // ==========================================================================

    private void put(Entry e) {
        remove(e.docId());
        byDocId.put(e.docId(), e);
        byHash.computeIfAbsent(e.docHash(), k -> new ArrayList<>()).add(e.docId());
    }

    private Entry remove(long docId) {
        Entry old = byDocId.remove(docId);
        if (old != null) {
            List<Long> ids = byHash.get(old.docHash());
            if (ids != null) {
                ids.remove(Long.valueOf(docId));
                if (ids.isEmpty()) {
                    byHash.remove(old.docHash());
                }
            }
        }
        return old;
    }

    /** 全量原子落盘（临时文件 + ATOMIC_MOVE，异常退出不损坏登记册）。 */
    private void save() {
        if (!enabled()) {
            return;
        }
        try {
            Path f = file();
            Path parent = f.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            StringBuilder sb = new StringBuilder(256 + byDocId.size() * 160);
            sb.append(HEADER_PREFIX).append("\tv1\tentries=").append(byDocId.size())
                    .append("\tat=").append(LocalDateTime.now()).append('\n');
            for (Entry e : byDocId.values()) {
                sb.append(e.docId()).append('\t')
                        .append(Base64.getUrlEncoder().withoutPadding()
                                .encodeToString((e.ownerId() == null ? "" : e.ownerId())
                                        .getBytes(StandardCharsets.UTF_8)))
                        .append('\t').append(e.docHash()).append('\t')
                        .append(String.join(",", e.chunkHashes())).append('\t')
                        .append(e.updatedAt() == null ? "" : e.updatedAt()).append('\n');
            }
            writeAtomically(f, sb.toString());
        } catch (Exception e) {
            // 演示代码：落盘失败只告警，内存登记册仍可拦截本次进程内的重复上传
            log.warn("[IngestDedup] 登记册落盘失败（内存登记仍生效）: {}", e.getMessage());
        }
    }

    private void writeAtomically(Path target, String content) throws IOException {
        Path parent = target.getParent();
        Path tmp = Files.createTempFile(parent, FILE_NAME, ".tmp");
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * 登记项（record 不可变）。
     *
     * @param docId       文档 ID
     * @param ownerId     上传者（去重按 owner 维度隔离，避免把别人的私有文档「借」给当前用户）
     * @param docHash     文档全文规范化后的 SHA-256
     * @param chunkHashes 实际入库切片的 SHA-256 列表（用于审计与 chunk 级命中统计）
     * @param updatedAt   登记时间（ISO-8601 字符串）
     */
    public record Entry(long docId, String ownerId, String docHash, List<String> chunkHashes, String updatedAt) {
    }
}
