package com.rag.rag.ingest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P9 去重登记册单元测试：本地文件持久化 + 进程重启加载 + 原子写 + 开关关闭不落盘。
 * 覆盖门禁③（重启后去重能力不丢）与④（关闭开关回退）。
 */
class DocHashStoreTest {

    @TempDir
    Path tmpDir;

    private MockEnvironment env;

    @BeforeEach
    void setUp() {
        env = new MockEnvironment();
        env.setProperty(DocHashStore.DIR_KEY, tmpDir.toString());
    }

    @Test
    void register_writesFileAndReloadRestoresEntries() throws Exception {
        DocHashStore store = new DocHashStore(env);
        store.register(new DocHashStore.Entry(101L, "alice", "hash-a", List.of("c1", "c2"), "2026-10-30T10:00:00"));
        store.register(new DocHashStore.Entry(102L, "bob", "hash-b", List.of("c3"), "2026-10-30T10:01:00"));

        Path file = store.file();
        assertTrue(Files.isRegularFile(file), "登记册应落盘");
        String text = Files.readString(file, StandardCharsets.UTF_8);
        assertTrue(text.startsWith("#INGESTDEDUP"), "表头含格式版本标识");

        // 模拟进程重启：新实例 @PostConstruct init() 从同一目录加载
        DocHashStore restarted = new DocHashStore(env);
        restarted.init();
        assertEquals(2, restarted.size(), "重启后登记册应完整恢复");
        assertEquals(2, restarted.findByHash("hash-a").get(0).chunkHashes().size());
        assertEquals("alice", restarted.findByHash("hash-a").get(0).ownerId(), "owner 经 base64url 编解码无损");
    }

    @Test
    void register_sameDocId_overwritesInsteadOfDuplicating() {
        DocHashStore store = new DocHashStore(env);
        store.register(new DocHashStore.Entry(200L, "alice", "old-hash", List.of("c1"), "t1"));
        store.register(new DocHashStore.Entry(200L, "alice", "new-hash", List.of("c2"), "t2"));

        assertEquals(1, store.size(), "同 docId 应覆盖登记");
        assertTrue(store.findByHash("old-hash").isEmpty(), "旧 hash 索引应同步移除");
        assertEquals(1, store.findByHash("new-hash").size());
    }

    @Test
    void unregister_removesEntryAndPersists() {
        DocHashStore store = new DocHashStore(env);
        store.register(new DocHashStore.Entry(300L, "alice", "hash-c", List.of("c1"), "t"));
        assertTrue(store.unregister(300L));
        assertFalse(store.unregister(300L), "重复取消登记应返回 false（幂等）");

        DocHashStore restarted = new DocHashStore(env);
        restarted.init();
        assertEquals(0, restarted.size(), "取消登记应已落盘");
        assertTrue(restarted.findByHash("hash-c").isEmpty());
    }

    @Test
    void disabled_doesNotWriteFile() {
        env.setProperty(DocHashStore.ENABLED_KEY, "false");
        DocHashStore store = new DocHashStore(env);
        store.init();
        store.register(new DocHashStore.Entry(400L, "alice", "hash-d", List.of("c1"), "t"));

        assertFalse(Files.exists(store.file()), "开关关闭时不落盘（回退 P8 行为）");
        assertEquals(0, store.size());
    }

    @Test
    void load_ignoresCorruptedLines() throws Exception {
        DocHashStore store = new DocHashStore(env);
        Files.createDirectories(tmpDir);
        Files.writeString(store.file(), "#INGESTDEDUP\tv1\tentries=2\tat=t\n"
                + "501\t" + java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("alice".getBytes(StandardCharsets.UTF_8)) + "\thash-e\tch1,ch2\tt\n"
                + "501\tbroken-line-without-tabs\n", StandardCharsets.UTF_8);

        store.init();
        assertEquals(1, store.size(), "坏行跳过、好行保留，不阻断启动");
        assertEquals(2, store.findByHash("hash-e").get(0).chunkHashes().size());
    }
}
