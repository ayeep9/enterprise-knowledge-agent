package com.rag.rag.retrieve;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * ============================================================================
 * P9 BM25 索引持久化 Bm25PersistStore（本地文件，原子写，进程重启即可加载）
 * ----------------------------------------------------------------------------
 * 背景（P8 遗留风险）：BM25 索引原本纯内存，进程重启后索引为空 → 若不重新上传文档，
 *   关键词路召回恒为 0（日志 "BM250片"），问答降级为纯向量，属于已知缺陷。
 *
 * 本类职责：把 {@link Bm25Index} 的切片快照（docId/chunkIndex/title/content）落到本地文件，
 *   启动时整体加载并重新分词建索引；索引变更（增量/删除/重建）后整体原子重写。
 *
 * 为什么选「本地文件」而不是 ES/Redis（ADR 记录见 docs，选型要点）：
 *   1. 硬性约束要求「不新增容器、不新增数据库依赖」，ES/Redis 方案要么加容器要么依赖既有
 *      Redis 的持久化策略（AOF/RDB 与本项目容器重建策略耦合），运维面更大；
 *   2. 演示规模（百~千级切片）整体重写代价可忽略（毫秒级），换来实现简单、可 diff、可备份；
 *   3. 原子写（临时文件 + ATOMIC_MOVE）保证「进程异常退出不损坏索引」：
 *      任何时刻磁盘上的文件要么是上一次完整快照，要么是这一次完整快照；
 *   4. 目录默认 data/bm25（项目内，已被 .gitignore 排除），不污染源码树、不入库。
 *
 * 生产推荐写法（Prod）：索引量大时改用 Lucene/ES 等倒排存储，或「内存索引 + WAL 增量日志」。
 *
 * 文件格式（UTF-8，Tab 分隔，首行表头；title/content 用 URL-safe Base64 编码，避免 Tab/换行冲突）：
 *   #BM25PERSIST	v1	rows=N	version=xxx	at=ISO-8601
 *   docId 	 chunkIndex 	 base64(title) 	 base64(content)
 */
@Slf4j
@Component
public class Bm25PersistStore {

    /** 持久化开关（默认 true；关闭后 Bm25Index 退回纯内存，行为对齐 P8） */
    public static final String ENABLED_KEY = "rag.bm25.persist.enabled";

    /** 索引目录（默认项目根下 data/bm25） */
    public static final String DIR_KEY = "rag.bm25.persist.dir";

    /** 索引文件名 */
    public static final String FILE_NAME = "bm25-index.tsv";

    /** 表头标识（格式版本） */
    private static final String HEADER_PREFIX = "#BM25PERSIST";

    private final Environment env;

    /**
     * Spring 构造注入。
     *
     * @param env 环境（实时读取 rag.bm25.persist.* 开关与目录，支持 Nacos 热刷新）
     */
    public Bm25PersistStore(Environment env) {
        this.env = env;
    }

    /** 持久化是否开启（实时读 Environment，Nacos 改开关免重启生效）。 */
    public boolean enabled() {
        return Boolean.TRUE.equals(env.getProperty(ENABLED_KEY, Boolean.class, Boolean.TRUE));
    }

    /** 索引目录。 */
    public Path dir() {
        String d = env.getProperty(DIR_KEY, String.class, "data/bm25");
        return Path.of(d == null || d.isBlank() ? "data/bm25" : d);
    }

    /** 索引文件路径。 */
    public Path file() {
        return dir().resolve(FILE_NAME);
    }

    /**
     * 加载磁盘索引快照。
     *
     * @return 加载结果（文件不存在时 rows 为空、found=false）
     */
    public LoadResult load() {
        long t0 = System.currentTimeMillis();
        Path f = file();
        if (!Files.isRegularFile(f)) {
            log.info("[Bm25Persist] 索引文件不存在（首次启动，空索引就绪）: {}", f.toAbsolutePath());
            return new LoadResult(List.of(), "empty", System.currentTimeMillis() - t0, f, false);
        }
        List<Row> rows = new ArrayList<>();
        String version = "unknown";
        int bad = 0;
        try {
            List<String> lines = Files.readAllLines(f, StandardCharsets.UTF_8);
            for (String line : lines) {
                if (line == null || line.isBlank()) {
                    continue;
                }
                if (line.startsWith(HEADER_PREFIX)) {
                    for (String part : line.split("\t")) {
                        if (part.startsWith("version=")) {
                            version = part.substring("version=".length()).trim();
                        }
                    }
                    continue;
                }
                String[] p = line.split("\t", -1);
                if (p.length < 4) {
                    bad++;
                    continue;
                }
                try {
                    rows.add(new Row(Long.parseLong(p[0].trim()),
                            Integer.parseInt(p[1].trim()),
                            decode(p[2]),
                            decode(p[3])));
                } catch (RuntimeException e) {
                    bad++;
                }
            }
        } catch (IOException e) {
            log.warn("[Bm25Persist] 索引文件读取失败（按空索引运行，不影响服务启动）: {}", e.getMessage());
            return new LoadResult(List.of(), "error", System.currentTimeMillis() - t0, f, false);
        }
        if (bad > 0) {
            log.warn("[Bm25Persist] 索引文件存在 {} 行无法解析已跳过", bad);
        }
        return new LoadResult(List.copyOf(rows), version, System.currentTimeMillis() - t0, f, true);
    }

    /**
     * 全量原子落盘（临时文件 + ATOMIC_MOVE）。
     *
     * @param rows 当前索引快照
     * @return 落盘结果（路径/行数/版本/耗时）
     * @throws IOException 写盘失败（调用方只告警，不影响内存索引可用性）
     */
    public SaveResult save(List<Row> rows) throws IOException {
        long t0 = System.currentTimeMillis();
        List<Row> safe = rows == null ? List.of() : rows;
        StringBuilder body = new StringBuilder(128 + safe.size() * 200);
        for (Row r : safe) {
            body.append(r.docId()).append('\t')
                    .append(r.chunkIndex()).append('\t')
                    .append(encode(r.title())).append('\t')
                    .append(encode(r.content())).append('\n');
        }
        String version = sha256(body.toString()).substring(0, 12);
        StringBuilder all = new StringBuilder(body.length() + 128);
        all.append(HEADER_PREFIX).append("\tv1\trows=").append(safe.size())
                .append("\tversion=").append(version)
                .append("\tat=").append(LocalDateTime.now()).append('\n')
                .append(body);
        Path f = file();
        Path parent = f.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = Files.createTempFile(parent, FILE_NAME, ".tmp");
        try {
            Files.writeString(tmp, all.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
        return new SaveResult(f, safe.size(), version, System.currentTimeMillis() - t0);
    }

    /**
     * 删除索引文件（关闭持久化或运维重建时使用）。
     */
    public void deleteFile() {
        try {
            boolean deleted = Files.deleteIfExists(file());
            if (deleted) {
                log.info("[Bm25Persist] 已删除索引文件: {}", file().toAbsolutePath());
            }
        } catch (IOException e) {
            log.warn("[Bm25Persist] 删除索引文件失败: {}", e.getMessage());
        }
    }

    private static String encode(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String decode(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        return new String(Base64.getUrlDecoder().decode(s), StandardCharsets.UTF_8);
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
     * 持久化的切片行。
     *
     * @param docId      文档 ID
     * @param chunkIndex 切片序号
     * @param title      标题
     * @param content    正文
     */
    public record Row(long docId, int chunkIndex, String title, String content) {
    }

    /**
     * 加载结果。
     *
     * @param rows      切片行
     * @param version   索引版本（落盘时计算的 sha256 前 12 位）
     * @param elapsedMs 加载耗时（毫秒）
     * @param file      索引文件路径
     * @param found     是否读到文件
     */
    public record LoadResult(List<Row> rows, String version, long elapsedMs, Path file, boolean found) {
    }

    /**
     * 落盘结果。
     *
     * @param file      索引文件路径
     * @param rows      行数
     * @param version   新版本号
     * @param elapsedMs 落盘耗时（毫秒）
     */
    public record SaveResult(Path file, int rows, String version, long elapsedMs) {
    }
}
