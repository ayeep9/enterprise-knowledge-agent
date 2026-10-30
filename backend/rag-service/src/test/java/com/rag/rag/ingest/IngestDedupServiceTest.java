package com.rag.rag.ingest;

import com.rag.common.entity.DocEntity;
import com.rag.common.repository.DocumentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P9 摄入层哈希去重单元测试（纯内存 + 临时目录，不依赖 MySQL/Milvus/MinIO）。
 * 覆盖门禁①（文档级重复拦截）、②（chunk 级折叠）、④（开关关闭回退）与登记册生命周期。
 */
class IngestDedupServiceTest {

    /** 临时登记册目录（不写项目 data/，避免污染工作树） */
    @TempDir
    Path tmpDir;

    private MockEnvironment env;
    private DocHashStore store;
    private DocumentRepository docRepo;
    private IngestDedupService service;

    @BeforeEach
    void setUp() {
        env = new MockEnvironment();
        env.setProperty(DocHashStore.DIR_KEY, tmpDir.toString());
        store = new DocHashStore(env);
        docRepo = mock(DocumentRepository.class);
        service = new IngestDedupService(env, store, docRepo);
    }

    /** 存活文档实体（deletedAt=null、status=PROCESSED）。 */
    private DocEntity liveDoc(long docId, String owner) {
        DocEntity d = new DocEntity();
        d.setDocId(docId);
        d.setTitle("员工手册");
        d.setFilename("员工手册.txt");
        d.setOwnerId(owner);
        d.setStatus("PROCESSED");
        d.setChunkCount(2);
        d.setCreatedAt(LocalDateTime.now());
        return d;
    }

    // ===================== 哈希与规范化 =====================

    @Test
    void documentHash_normalizesWhitespaceAndLineEndings() {
        String a = "第一行\r\n第二行\r\n\r\n\r\n第三行   \n";
        String b = "第一行\n第二行\n\n第三行";
        assertEquals(service.documentHash(a), service.documentHash(b),
                "换行风格/行尾空白/连续空行差异不应影响文档 hash");
        assertEquals(64, service.documentHash(a).length(), "SHA-256 hex 应为 64 位");
    }

    @Test
    void documentHash_differsForDifferentContent() {
        assertNotEquals(service.documentHash("员工手册 A"), service.documentHash("员工手册 B"));
    }

    @Test
    void chunkHash_ignoresAllWhitespace() {
        assertEquals(service.chunkHash("请假 流程 是什么"),
                service.chunkHash("请假流程是什么\n"), "切片内空白差异不应影响 chunk hash");
    }

    // ===================== 文档级去重（门禁①） =====================

    @Test
    void findLiveDuplicate_hitsRegisteredLiveDoc() {
        String hash = service.documentHash("员工手册正文");
        service.register(10L, "alice", hash, List.of("h1", "h2"));
        when(docRepo.findById(10L)).thenReturn(Optional.of(liveDoc(10L, "alice")));

        DocEntity hit = service.findLiveDuplicate(hash, "alice");
        assertNotNull(hit, "同 owner 存活文档应命中重复");
        assertEquals(10L, hit.getDocId());
        assertEquals(1, service.registeredDocs());
    }

    @Test
    void findLiveDuplicate_ignoresOtherOwner() {
        String hash = service.documentHash("员工手册正文");
        service.register(10L, "alice", hash, List.of("h1"));
        when(docRepo.findById(10L)).thenReturn(Optional.of(liveDoc(10L, "alice")));

        assertNull(service.findLiveDuplicate(hash, "bob"), "跨 owner 不判重（避免泄露他人私有文档 ID）");
        assertEquals(1, service.registeredDocs(), "非 owner 查询不应清理他人登记");
    }

    @Test
    void findLiveDuplicate_softDeletedDoc_isTreatedAsNotDuplicate() {
        String hash = service.documentHash("员工手册正文");
        service.register(11L, "alice", hash, List.of("h1"));
        DocEntity deleted = liveDoc(11L, "alice");
        deleted.setDeletedAt(LocalDateTime.now().minusHours(1));
        when(docRepo.findById(11L)).thenReturn(Optional.of(deleted));

        assertNull(service.findLiveDuplicate(hash, "alice"), "回收站文档不参与去重（删除后可重新上传）");
        assertEquals(0, service.registeredDocs(), "陈旧登记应被清理");
    }

    @Test
    void findLiveDuplicate_missingOrFailedDoc_isTreatedAsNotDuplicate() {
        String hash = service.documentHash("员工手册正文");
        service.register(12L, "alice", hash, List.of("h1"));
        DocEntity failed = liveDoc(12L, "alice");
        failed.setStatus("FAILED");
        when(docRepo.findById(12L)).thenReturn(Optional.of(failed));
        assertNull(service.findLiveDuplicate(hash, "alice"));

        service.register(13L, "alice", hash, List.of("h1"));
        when(docRepo.findById(13L)).thenReturn(Optional.empty());
        assertNull(service.findLiveDuplicate(hash, "alice"), "已彻底删除的文档不判重");
        assertEquals(0, service.registeredDocs());
    }

    @Test
    void findLiveDuplicate_disabled_neverHits() {
        String hash = service.documentHash("员工手册正文");
        env.setProperty(IngestDedupService.ENABLED_KEY, "false");
        // 关心的是「开关关闭时即使登记册里有也不命中」（这里不 mock docRepo，命中就说明逻辑错）
        service.register(14L, "alice", hash, List.of("h1"));
        assertNull(service.findLiveDuplicate(hash, "alice"));
        assertFalse(service.enabled());
    }

    // ===================== chunk 级折叠（门禁②） =====================

    @Test
    void foldChunks_exactDuplicateChunks_areFolded() {
        List<String> chunks = List.of(
                "员工请假需提交申请并由主管审批",
                "员工请假需提交申请并由主管审批",   // 完全重复
                "年假 5 天起，病假需附医院证明");
        IngestDedupService.FoldResult r = service.foldChunks(chunks);

        assertEquals(2, r.chunks().size(), "重复切片应折叠为 1 份");
        assertEquals(1, r.foldedCount());
        assertEquals(0, r.chunks().get(0).chunkIndex());
        assertEquals(1, r.chunks().get(1).chunkIndex(), "折叠后切片序号应连续重排");
        assertTrue(r.chunks().get(1).content().contains("年假"));
    }

    @Test
    void foldChunks_nearDuplicateAboveThreshold_isFolded() {
        env.setProperty(IngestDedupService.CHUNK_SIM_KEY, "0.8");
        List<String> chunks = List.of(
                "报销流程：填写报销单并附发票，提交财务审核后打款",
                "报销流程：填写报销单并附发票，提交财务审核后付款",  // 高度一致
                "出差住宿标准按城市等级执行");
        IngestDedupService.FoldResult r = service.foldChunks(chunks);
        assertEquals(2, r.chunks().size(), "Jaccard≥阈值应折叠");
        assertEquals(1, r.foldedCount());
    }

    @Test
    void foldChunks_distinctChunks_areKept() {
        List<String> chunks = List.of(
                "员工请假需提交申请并由主管审批",
                "年假 5 天起，病假需附医院证明",
                "报销需在费用发生后 30 天内提交");
        IngestDedupService.FoldResult r = service.foldChunks(chunks);
        assertEquals(3, r.chunks().size());
        assertEquals(0, r.foldedCount());
        assertEquals("员工请假需提交申请并由主管审批", r.chunks().get(0).content(), "保留原文不修改内容");
    }

    @Test
    void foldChunks_disabled_keepsAllChunks() {
        env.setProperty(IngestDedupService.ENABLED_KEY, "false");
        List<String> chunks = List.of("重复内容", "重复内容", "另一段内容");
        IngestDedupService.FoldResult r = service.foldChunks(chunks);
        assertEquals(3, r.chunks().size(), "开关关闭时不去重（回退 P8 行为）");
        assertEquals(0, r.foldedCount());
    }

    // ===================== 开关与阈值 =====================

    @Test
    void switches_defaultsAndOverrides() {
        assertTrue(service.enabled(), "去重默认开启");
        assertFalse(service.force(), "强制覆盖默认关闭");
        assertEquals(0.98d, service.chunkSimilarityThreshold(), 1e-9);

        env.setProperty(IngestDedupService.FORCE_KEY, "true");
        env.setProperty(IngestDedupService.CHUNK_SIM_KEY, "1.7");
        assertTrue(service.force());
        assertEquals(1.0d, service.chunkSimilarityThreshold(), 1e-9, "阈值应钳制到 [0,1]");
    }

    @Test
    void registerAndUnregister_keepStoreConsistent() {
        String hash = service.documentHash("员工手册正文");
        service.register(20L, "alice", hash, List.of("c1", "c2"));
        assertEquals(1, service.registeredDocs());
        assertEquals(2, store.findByHash(hash).get(0).chunkHashes().size());

        service.unregister(20L);
        assertEquals(0, service.registeredDocs());
        assertTrue(store.findByHash(hash).isEmpty());
    }

    @Test
    void register_disabled_doesNotTouchStore() {
        env.setProperty(IngestDedupService.ENABLED_KEY, "false");
        service.register(21L, "alice", service.documentHash("x"), List.of("c1"));
        assertEquals(0, service.registeredDocs(), "开关关闭时不登记");
    }

    @Test
    void similarity_isSymmetricAndBounded() {
        double s = IngestDedupService.similarity("abcdef", "abcdef");
        assertEquals(1.0d, s, 1e-9);
        assertEquals(IngestDedupService.similarity("abcdef", "abcxyz"),
                IngestDedupService.similarity("abcxyz", "abcdef"), 1e-9);
        assertEquals(0.0d, IngestDedupService.similarity("", "abc"), 1e-9);
    }
}
