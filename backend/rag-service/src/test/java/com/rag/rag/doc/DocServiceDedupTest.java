package com.rag.rag.doc;

import com.rag.common.entity.DocEntity;
import com.rag.common.obs.BadCaseService;
import com.rag.common.repository.DocPermissionRepository;
import com.rag.common.repository.DocumentRepository;
import com.rag.common.repository.OutboxRepository;
import com.rag.rag.config.MinioProperties;
import com.rag.rag.config.RecycleProperties;
import com.rag.rag.embedding.EmbeddingClient;
import com.rag.rag.ingest.DocHashStore;
import com.rag.rag.ingest.IngestDedupService;
import com.rag.rag.parser.DocParser;
import com.rag.rag.parser.TextChunker;
import com.rag.rag.retrieve.Bm25Index;
import com.rag.rag.vector.MilvusVectorStore;
import io.minio.MinioClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.PlatformTransactionManager;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P9 摄入链路去重集成单元测试（全 mock 外部依赖，真实去重服务 + 临时登记册）。
 * 覆盖门禁①（重复文档拦截：Milvus/BM25/MinIO 均不新增）、②（chunk 折叠计数回执）、
 * ④（开关关闭 + 强制覆盖回退）、⑦（存量兼容：软删后重新上传可正常入库）。
 */
class DocServiceDedupTest {

    @TempDir
    Path tmpDir;

    private DocService service;
    private MockEnvironment env;
    private IngestDedupService dedup;
    private DocHashStore store;

    private DocumentRepository docRepo;
    private DocPermissionRepository permRepo;
    private OutboxRepository outboxRepo;
    private MinioClient minioClient;
    private DocParser parser;
    private TextChunker chunker;
    private EmbeddingClient embeddingClient;
    private MilvusVectorStore vectorStore;
    private Bm25Index bm25Index;
    private UploadValidator uploadValidator;
    private BadCaseService badCase;

    private static final String TEXT = "员工手册正文：请假流程需提交申请并由主管审批，年假5天起。";

    @BeforeEach
    void setUp() throws Exception {
        env = new MockEnvironment();
        env.setProperty(DocHashStore.DIR_KEY, tmpDir.toString());
        store = new DocHashStore(env);
        docRepo = mock(DocumentRepository.class);
        dedup = new IngestDedupService(env, store, docRepo);

        permRepo = mock(DocPermissionRepository.class);
        outboxRepo = mock(OutboxRepository.class);
        minioClient = mock(MinioClient.class);
        parser = mock(DocParser.class);
        chunker = mock(TextChunker.class);
        embeddingClient = mock(EmbeddingClient.class);
        vectorStore = mock(MilvusVectorStore.class);
        bm25Index = mock(Bm25Index.class);
        uploadValidator = mock(UploadValidator.class);
        badCase = mock(BadCaseService.class);

        service = new DocService(docRepo, permRepo, outboxRepo, minioClient, new MinioProperties(),
                parser, chunker, embeddingClient, vectorStore, bm25Index, uploadValidator,
                new RecycleProperties(), badCase, mock(PlatformTransactionManager.class));
        service.setIngestDedupService(dedup);

        when(uploadValidator.validate(any())).thenReturn(TEXT.getBytes(StandardCharsets.UTF_8));
        when(parser.parseToString(any(), anyString())).thenReturn(TEXT);
        when(chunker.chunk(anyString())).thenReturn(List.of("请假流程需提交申请", "年假5天起"));
        when(embeddingClient.embed(anyList())).thenReturn(List.of(List.of(0.1f, 0.2f), List.of(0.3f, 0.4f)));
        when(docRepo.save(any(DocEntity.class))).thenAnswer(inv -> {
            DocEntity d = inv.getArgument(0);
            if (d.getDocId() == null) {
                d.setDocId(555L);
            }
            return d;
        });
    }

    /** 构造上传用的 multipart 文件。 */
    private MockMultipartFile file() {
        return new MockMultipartFile("file", "员工手册.txt", "text/plain",
                TEXT.getBytes(StandardCharsets.UTF_8));
    }

    /** 已存在的同内容存活文档（docId=501）。 */
    private DocEntity existingDoc() {
        DocEntity d = new DocEntity();
        d.setDocId(501L);
        d.setTitle("员工手册");
        d.setFilename("员工手册.txt");
        d.setOwnerId("alice");
        d.setStatus("PROCESSED");
        d.setChunkCount(2);
        d.setCreatedAt(LocalDateTime.now().minusDays(3));
        return d;
    }

    // ===================== 门禁① 重复文档拦截 =====================

    @Test
    void upload_duplicateContent_isInterceptedWithoutSideEffects() throws Exception {
        String hash = dedup.documentHash(TEXT);
        dedup.register(501L, "alice", hash, List.of("c1", "c2"));
        when(docRepo.findById(501L)).thenReturn(Optional.of(existingDoc()));

        var dto = service.upload(file(), "员工手册", "alice");

        assertEquals(501L, dto.getDocId(), "应返回既有文档 DTO（不新建文档行）");
        assertTrue(dto.getDuplicate(), "应带重复标识");
        assertEquals(501L, dto.getDuplicateOfDocId());
        assertEquals(0, dto.getFoldedChunks());

        // 关键：完全不产生副作用
        verify(docRepo, never()).save(any(DocEntity.class));
        verify(minioClient, never()).putObject(any());
        verify(vectorStore, never()).insertChunks(anyList());
        verify(bm25Index, never()).indexRows(anyList());
        assertEquals(1, store.size(), "登记册不应新增登记项");
    }

    @Test
    void upload_firstTime_isIndexedAndRegistered() {
        var dto = service.upload(file(), "员工手册", "alice");

        assertFalse(dto.getDuplicate(), "首次上传不是重复");
        assertEquals(0, dto.getFoldedChunks());
        assertEquals(555L, dto.getDocId());
        verify(vectorStore, times(1)).insertChunks(anyList());
        verify(bm25Index, times(1)).indexRows(anyList());
        assertEquals(1, store.size(), "入库成功后应登记文档 hash");
        assertNotNull(store.findByHash(dedup.documentHash(TEXT)).get(0));
    }

    @Test
    void upload_sameContentDifferentOwner_isNotDuplicate() {
        String hash = dedup.documentHash(TEXT);
        dedup.register(501L, "alice", hash, List.of("c1", "c2"));
        when(docRepo.findById(501L)).thenReturn(Optional.of(existingDoc()));

        var dto = service.upload(file(), "员工手册", "bob");

        assertFalse(dto.getDuplicate(), "跨 owner 不判重（权限隔离）");
        verify(vectorStore).insertChunks(anyList());
    }

    @Test
    void upload_afterSoftDelete_canBeUploadedAgain() {
        String hash = dedup.documentHash(TEXT);
        dedup.register(501L, "alice", hash, List.of("c1", "c2"));
        DocEntity deleted = existingDoc();
        deleted.setDeletedAt(LocalDateTime.now().minusHours(1));
        when(docRepo.findById(501L)).thenReturn(Optional.of(deleted));

        var dto = service.upload(file(), "员工手册", "alice");

        assertFalse(dto.getDuplicate(), "回收站文档不参与判重（E2E 一次性文档语义）");
        verify(vectorStore).insertChunks(anyList());
    }

    // ===================== 强制覆盖 / 开关回退 =====================

    @Test
    void upload_duplicateWithForce_proceedsToIndex() {
        String hash = dedup.documentHash(TEXT);
        dedup.register(501L, "alice", hash, List.of("c1", "c2"));
        when(docRepo.findById(501L)).thenReturn(Optional.of(existingDoc()));
        env.setProperty(IngestDedupService.FORCE_KEY, "true");

        var dto = service.upload(file(), "员工手册", "alice");

        assertFalse(dto.getDuplicate(), "强制覆盖时应照常入库");
        verify(vectorStore).insertChunks(anyList());
    }

    @Test
    void upload_dedupDisabled_behavesLikeP8() {
        env.setProperty(IngestDedupService.ENABLED_KEY, "false");
        String hash = new IngestDedupService(env, store, docRepo).documentHash(TEXT);
        // 即便历史上存在同内容文档，开关关闭也不拦截
        when(docRepo.findById(501L)).thenReturn(Optional.of(existingDoc()));

        var dto = service.upload(file(), "员工手册", "alice");

        assertFalse(dto.getDuplicate(), "开关关闭时不判重（回退 P8）");
        verify(vectorStore).insertChunks(anyList());
        assertEquals(0, store.size(), "开关关闭时不写登记册");
        assertNotNull(hash);
    }

    // ===================== 门禁② chunk 折叠回执 =====================

    @Test
    void upload_duplicateChunks_areFoldedAndReported() {
        when(chunker.chunk(anyString())).thenReturn(List.of("请假流程需提交申请", "请假流程需提交申请", "年假5天起"));
        when(embeddingClient.embed(anyList())).thenReturn(List.of(List.of(0.1f), List.of(0.2f)));

        var dto = service.upload(file(), "员工手册", "alice");

        assertEquals(1, dto.getFoldedChunks(), "同文档内重复切片应折叠 1 片");
        assertEquals(2, dto.getChunkCount(), "实际入库切片数为折叠后数量");
        verify(vectorStore).insertChunks(anyList());
    }
}
