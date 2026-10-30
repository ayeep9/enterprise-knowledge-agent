package com.rag.rag.retrieve;

import com.rag.rag.vector.MilvusVectorStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P9 BM25 索引本地文件持久化单元测试（纯内存 + 临时目录，不依赖 Milvus/MySQL）。
 * 覆盖门禁③（进程重启后索引直接加载、检索命中和重启前一致）与④（开关关闭回退内存索引）。
 */
class Bm25PersistenceTest {

    @TempDir
    Path tmpDir;

    private MockEnvironment env;
    private Bm25PersistStore persist;

    @BeforeEach
    void setUp() {
        env = new MockEnvironment();
        env.setProperty(Bm25PersistStore.DIR_KEY, tmpDir.toString());
        persist = new Bm25PersistStore(env);
    }

    /** 三个典型切片（与 P8 Bm25IndexTest 同构，便于比对检索命中）。 */
    private List<MilvusVectorStore.ChunkRow> rows() {
        return List.of(
                new MilvusVectorStore.ChunkRow(1L, 0,
                        "员工请假流程：提交申请后由直属主管审批，再报HR备案。年假5天起。", "员工手册", List.of()),
                new MilvusVectorStore.ChunkRow(2L, 0,
                        "产品定价：标准版每月99元，企业版每月399元，含知识库与权限管理。", "产品手册", List.of()),
                new MilvusVectorStore.ChunkRow(3L, 1,
                        "发布窗口为每周三22点到24点，变更需要审批，回滚按预案执行。", "运维规范", List.of())
        );
    }

    // ===================== Store 层 =====================

    @Test
    void saveAndLoad_roundTripsRowsWithVersion() throws Exception {
        Bm25PersistStore.SaveResult sr = persist.save(List.of(
                new Bm25PersistStore.Row(9L, 0, "标\t题", "内容 含空格 与\n换行")));
        assertTrue(Files.isRegularFile(sr.file()), "快照文件应落盘");
        assertEquals(1, sr.rows());
        assertEquals(12, sr.version().length(), "版本号取 sha256 前 12 位");

        Bm25PersistStore.LoadResult lr = persist.load();
        assertTrue(lr.found());
        assertEquals(1, lr.rows().size());
        assertEquals(sr.version(), lr.version(), "版本号应与落盘时一致（用于判断快照是否为最新）");
        assertEquals("标\t题", lr.rows().get(0).title(), "Base64 编码应无损还原 Tab");
        assertTrue(lr.rows().get(0).content().contains("换行"));
    }

    @Test
    void load_missingFile_returnsEmptyResult() {
        Bm25PersistStore.LoadResult lr = persist.load();
        assertFalse(lr.found());
        assertTrue(lr.rows().isEmpty());
        assertEquals("empty", lr.version());
    }

    @Test
    void load_corruptedLine_isSkipped() throws Exception {
        persist.save(List.of(new Bm25PersistStore.Row(1L, 0, "t", "c")));
        Files.writeString(persist.file(), "broken\tline\n", StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.APPEND);
        Bm25PersistStore.LoadResult lr = persist.load();
        assertEquals(1, lr.rows().size(), "坏行跳过，好行保留");
    }

    // ===================== Index 层（门禁③ 重启一致性） =====================

    @Test
    void indexRows_persistsSnapshot_andRestartLoadsSameHits() {
        Bm25Index before = new Bm25Index(new JiebaTokenizer(), persist);
        before.indexRows(rows());
        assertEquals(3, before.size());
        assertTrue(Files.isRegularFile(persist.file()), "增量索引后应立即落盘（无需等停机）");
        List<ScoredChunk> hitsBefore = before.search("请假流程是什么", Set.of(1L, 2L, 3L), 5);
        assertEquals(1L, hitsBefore.get(0).docId(), "重启前应命中员工手册");

        // 模拟进程重启：新实例（内存索引为空）→ restoreFromDisk 直接加载快照
        Bm25Index after = new Bm25Index(new JiebaTokenizer(), persist);
        assertEquals(0, after.size(), "新实例内存索引初始为空");
        after.restoreFromDisk();
        assertEquals(3, after.size(), "应加载重启前的全部切片（无需重新上传文档）");
        assertNotEquals("empty", after.indexVersion(), "版本号应来自快照");
        List<ScoredChunk> hitsAfter = after.search("请假流程是什么", Set.of(1L, 2L, 3L), 5);
        assertEquals(hitsBefore.size(), hitsAfter.size(), "重启前后命中数量一致");
        assertEquals(hitsBefore.get(0).docId(), hitsAfter.get(0).docId(), "重启前后首位命中一致");
        assertEquals(hitsBefore.get(0).score(), hitsAfter.get(0).score(), 1e-6, "重启前后打分一致");
    }

    @Test
    void removeByDocId_updatesSnapshot() {
        Bm25Index index = new Bm25Index(new JiebaTokenizer(), persist);
        index.indexRows(rows());
        index.removeByDocId(2L);
        assertEquals(2, index.size());

        Bm25Index restarted = new Bm25Index(new JiebaTokenizer(), persist);
        restarted.restoreFromDisk();
        assertEquals(2, restarted.size(), "删除也应落盘（重启不复活已删切片）");
        assertTrue(restarted.search("定价多少钱", Set.of(1L, 2L, 3L), 5).stream()
                .noneMatch(s -> s.docId() == 2L));
    }

    @Test
    void rebuild_replacesIndexAndSnapshot() {
        Bm25Index index = new Bm25Index(new JiebaTokenizer(), persist);
        index.indexRows(rows());
        int n = index.rebuild(List.of(new MilvusVectorStore.ChunkRow(7L, 0,
                "全新知识库：只保留这一条切片。", "新手册", List.of())));
        assertEquals(1, n, "全量重建应清空旧索引");
        // 重建后落盘会把 indexVersion 覆盖为快照 sha256 前 12 位（rebuild-<ts> 只是落盘前的临时标记）
        assertNotEquals("empty", index.indexVersion(), "重建后应有版本号");

        Bm25Index restarted = new Bm25Index(new JiebaTokenizer(), persist);
        restarted.restoreFromDisk();
        assertEquals(1, restarted.size(), "重建结果应已落盘");
    }

    // ===================== 门禁④ 开关关闭回退 P8 =====================

    @Test
    void persistDisabled_keepsMemoryOnlyIndex() {
        env.setProperty(Bm25PersistStore.ENABLED_KEY, "false");
        Bm25Index index = new Bm25Index(new JiebaTokenizer(), persist);
        index.indexRows(rows());

        assertEquals(3, index.size(), "内存索引仍可用（功能不退化）");
        assertFalse(Files.exists(persist.file()), "开关关闭时不落盘（完全回退 P8 内存索引）");
        Bm25Index fresh = new Bm25Index(new JiebaTokenizer(), persist);
        fresh.restoreFromDisk();
        assertEquals(0, fresh.size(), "开关关闭时重启加载为空（P8 行为）");
    }

    @Test
    void noPersistStore_behavesLikeP8() {
        // P8 单测兼容路径：单参构造器（persist=null）时所有持久化动作静默跳过
        Bm25Index index = new Bm25Index(new JiebaTokenizer());
        index.indexRows(rows());
        assertEquals(3, index.size());
        assertFalse(index.persistEnabled());
        assertEquals(0, index.loadFromPersistence());
        assertNull(index.persistFile(), "无持久化组件时不应暴露快照路径");
    }
}
