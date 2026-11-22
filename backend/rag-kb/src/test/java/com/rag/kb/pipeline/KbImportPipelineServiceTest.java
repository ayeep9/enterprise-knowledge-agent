package com.rag.kb.pipeline;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.kb.audit.ImportAuditPublisher;
import com.rag.kb.config.ImportProperties;
import com.rag.kb.entity.ImportTaskStatus;
import com.rag.kb.entity.KbImportTaskEntity;
import com.rag.kb.pipeline.aspect.KbSpaceGuard;
import com.rag.kb.pipeline.dto.ImportTaskVO;
import com.rag.kb.repository.KbImportTaskRepository;
import com.rag.rag.config.MinioProperties;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P17 上传入口单测（门禁②⑤）：参数校验、白名单拦截、并发上限、MQ 投递与降级。
 */
class KbImportPipelineServiceTest {

    private ImportProperties props;
    private KbSpaceGuard guard;
    private KbImportTaskRepository taskRepository;
    private MinioClient minioClient;
    private MinioProperties minioProperties;
    private ObjectProvider<RabbitTemplate> rabbitProvider;
    private RabbitTemplate rabbitTemplate;
    private ImportTaskProcessor processor;
    private ImportAuditPublisher audit;
    private KbImportPipelineService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        props = new ImportProperties();
        props.setMaxBatchCount(2);
        props.setMaxConcurrentTasks(1);
        guard = mock(KbSpaceGuard.class);
        taskRepository = mock(KbImportTaskRepository.class);
        minioClient = mock(MinioClient.class);
        minioProperties = mock(MinioProperties.class);
        rabbitProvider = mock(ObjectProvider.class);
        rabbitTemplate = mock(RabbitTemplate.class);
        processor = mock(ImportTaskProcessor.class);
        audit = mock(ImportAuditPublisher.class);
        service = new KbImportPipelineService(props, guard, taskRepository, minioClient, minioProperties,
                rabbitProvider, processor, audit);
        when(guard.resolveKbId(any(), anyString())).thenReturn("kb-alice");
        when(taskRepository.countByStatusIn(ImportTaskStatus.ACTIVE)).thenReturn(0L);
        when(taskRepository.save(any(KbImportTaskEntity.class))).thenAnswer(inv -> {
            KbImportTaskEntity e = inv.getArgument(0);
            if (e.getId() == null) {
                e.setId(5L);
            }
            return e;
        });
        when(minioProperties.getBucket()).thenReturn("rag-docs");
        when(rabbitProvider.getIfAvailable()).thenReturn(rabbitTemplate);
    }

    private MultipartFile file(String name, String content) {
        return new MockMultipartFile("files", name, "text/plain", content.getBytes());
    }

    @Test
    @DisplayName("空文件列表被拒（参数校验）")
    void emptyFilesRejected() {
        BizException e = assertThrows(BizException.class, () -> service.uploadBatch(List.of(), null, null, "alice"));
        assertEquals(ErrorCode.BAD_REQUEST, e.getErrorCode());
    }

    @Test
    @DisplayName("超过批量上限被拒")
    void tooManyFilesRejected() {
        List<MultipartFile> files = List.of(file("a.txt", "x"), file("b.txt", "x"), file("c.txt", "x"));
        assertThrows(BizException.class, () -> service.uploadBatch(files, null, null, "alice"));
        verify(taskRepository, never()).save(any());
    }

    @Test
    @DisplayName("并发导入任务达到上限时拒绝新上传（Nacos 热调 max-concurrent-tasks）")
    void concurrentLimitRejected() {
        when(taskRepository.countByStatusIn(ImportTaskStatus.ACTIVE)).thenReturn(1L);
        assertThrows(BizException.class,
                () -> service.uploadBatch(List.of(file("a.txt", "x")), null, null, "alice"));
    }

    @Test
    @DisplayName("白名单外格式：任务直接 FAILED 且不入 MQ（门禁②）")
    void disallowedExtensionFailsWithoutMq() throws Exception {
        List<ImportTaskVO> out = service.uploadBatch(List.of(file("virus.exe", "x")), null, null, "alice");

        assertEquals(1, out.size());
        assertEquals("FAILED", out.get(0).status());
        assertEquals("FILE_TYPE_NOT_ALLOWED", out.get(0).errorType());
        verify(minioClient, never()).putObject(any(PutObjectArgs.class));
        verify(rabbitTemplate, never()).convertAndSend(anyString(), anyString(), any(Object.class));
    }

    @Test
    @DisplayName("合法文件：存 MinIO → UPLOADED → 投递主队列（门禁①）")
    void validFileUploadedAndDispatched() throws Exception {
        List<ImportTaskVO> out = service.uploadBatch(List.of(file("手册.txt", "正文")), null, "员工手册", "alice");

        assertEquals(1, out.size());
        assertEquals("UPLOADED", out.get(0).status());
        assertEquals(5L, out.get(0).taskId());
        assertNotNull(out.get(0).traceId());
        verify(minioClient).putObject(any(PutObjectArgs.class));
        verify(rabbitTemplate).convertAndSend(eq(com.rag.kb.mq.KbImportMqConstants.EXCHANGE),
                eq(com.rag.kb.mq.KbImportMqConstants.MAIN_ROUTING_KEY), any(Object.class), any(org.springframework.amqp.core.MessagePostProcessor.class));
    }

    @Test
    @DisplayName("MQ 关闭（无 RabbitTemplate）→ 同步降级处理")
    void mqDisabledFallsBackToSync() throws Exception {
        when(rabbitProvider.getIfAvailable()).thenReturn(null);

        service.uploadBatch(List.of(file("手册.txt", "正文")), null, null, "alice");

        verify(processor).handle(any());
        verify(rabbitTemplate, never()).convertAndSend(anyString(), anyString(), any(Object.class), any(org.springframework.amqp.core.MessagePostProcessor.class));
    }

    @Test
    @DisplayName("死信重推：非 DEAD 任务被拒")
    void retryDeadRejectsNonDeadTask() {
        KbImportTaskEntity task = new KbImportTaskEntity();
        task.setId(3L);
        task.setStatus(ImportTaskStatus.SUCCESS);
        when(taskRepository.findById(3L)).thenReturn(java.util.Optional.of(task));

        assertThrows(BizException.class, () -> service.retryDead(3L, "alice"));
    }

    @Test
    @DisplayName("死信重推：重置重试计数并重新入队（门禁③）")
    void retryDeadRequeues() {
        KbImportTaskEntity task = new KbImportTaskEntity();
        task.setId(3L);
        task.setKbId("kb-alice");
        task.setOwnerId("alice");
        task.setFilename("手册.txt");
        task.setTraceId("t-3");
        task.setStatus(ImportTaskStatus.DEAD);
        task.setRetryCount(3);
        task.setErrorType("TimeoutException");
        when(taskRepository.findById(3L)).thenReturn(java.util.Optional.of(task));

        ImportTaskVO vo = service.retryDead(3L, "alice");

        assertEquals("UPLOADED", vo.status());
        assertEquals(0, vo.retryCount());
        verify(rabbitTemplate).convertAndSend(anyString(), anyString(), any(Object.class), any(org.springframework.amqp.core.MessagePostProcessor.class));
    }

    @Test
    @DisplayName("总开关关闭 → 拒绝上传（软回滚）")
    void disabledRejectsUpload() throws Exception {
        props.setEnabled(false);
        assertThrows(BizException.class,
                () -> service.uploadBatch(List.of(file("a.txt", "x")), null, null, "alice"));
        verify(minioClient, never()).putObject(any(PutObjectArgs.class));
    }
}
