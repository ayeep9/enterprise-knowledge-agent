package com.rag.kb.pipeline;

import com.rag.agent.toolkit.audit.ImportAuditStatus;
import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.IdGenerator;
import com.rag.kb.audit.ImportAuditPublisher;
import com.rag.kb.config.ImportProperties;
import com.rag.kb.entity.ImportTaskStatus;
import com.rag.kb.entity.KbImportTaskEntity;
import com.rag.kb.pipeline.aspect.KbSpaceGuard;
import com.rag.kb.pipeline.aspect.RequireKbOwner;
import com.rag.kb.pipeline.dto.ImportTaskVO;
import com.rag.kb.mq.ImportTaskMessage;
import com.rag.kb.mq.KbImportMqConstants;
import com.rag.kb.repository.KbImportTaskRepository;
import com.rag.kb.space.KbQuotaService;
import com.rag.kb.space.aspect.RequireKbRole;
import com.rag.kb.space.rbac.KbRole;
import com.rag.rag.config.MinioProperties;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * ============================================================================
 * 导入流水线编排 KbImportPipelineService（P17）
 * ----------------------------------------------------------------------------
 * 上传入口的标准流程（门禁①）：
 *   校验（数量/大小/白名单）→ 建任务 PENDING → MinIO 存源文件 → UPLOADED
 *   → MQ 入队（主队列）→ 由 ImportDocumentConsumer 异步解析/分片/向量化 → SUCCESS。
 * 死信重推（门禁③）：校验任务归属 → 重置 retry-count/状态 → 重新入队。
 * 权限（门禁④）：方法级 @RequireKbOwner，越权由切面拦为 403 + 审计 DENIED。
 * 降级：ai.kb.import.mq-enabled=false 时无 MQ Bean，退化为同步处理（不重试）。
 * ============================================================================
 */
@Service
public class KbImportPipelineService {

    private static final Logger log = LoggerFactory.getLogger(KbImportPipelineService.class);

    /** 对象名最大文件名长度。 */
    private static final int MAX_NAME_LEN = 120;

    private final ImportProperties props;

    private final KbSpaceGuard guard;

    private final KbImportTaskRepository taskRepository;

    private final MinioClient minioClient;

    private final MinioProperties minioProperties;

    private final ObjectProvider<RabbitTemplate> rabbitTemplateProvider;

    private final ImportTaskProcessor processor;

    private final ImportAuditPublisher audit;

    /** P19：空间配额服务（可选注入，缺失时不做配额校验，保持 P17 行为）。 */
    private KbQuotaService quotaService;

    /**
     * Spring 构造注入。
     *
     * @param props                 导入配置
     * @param guard                 空间守卫
     * @param taskRepository        任务仓库
     * @param minioClient           MinIO 客户端
     * @param minioProperties       MinIO 配置
     * @param rabbitTemplateProvider MQ 模板（可能不存在：MQ 关闭）
     * @param processor             任务处理器（同步降级时直接调用）
     * @param audit                 导入审计
     */
    public KbImportPipelineService(ImportProperties props, KbSpaceGuard guard,
                                   KbImportTaskRepository taskRepository, MinioClient minioClient,
                                   MinioProperties minioProperties,
                                   @Qualifier("kbImportRabbitTemplate")
                                   ObjectProvider<RabbitTemplate> rabbitTemplateProvider,
                                   ImportTaskProcessor processor, ImportAuditPublisher audit) {
        this.props = props;
        this.guard = guard;
        this.taskRepository = taskRepository;
        this.minioClient = minioClient;
        this.minioProperties = minioProperties;
        this.rabbitTemplateProvider = rabbitTemplateProvider;
        this.processor = processor;
        this.audit = audit;
    }

    /** 导入入口开关（Nacos ai.kb.import.enabled 热刷新）。 */
    public boolean enabled() {
        return props.isEnabled();
    }

    /**
     * P19：配额服务 setter 注入（保持 P17 的 8 参构造器与既有单测不变）。
     *
     * @param quotaService 空间配额服务
     */
    @Autowired(required = false)
    public void setKbQuotaService(KbQuotaService quotaService) {
        this.quotaService = quotaService;
    }

    /**
     * 批量上传：校验 → 存 MinIO → 入队。
     *
     * @param files  文件列表
     * @param kbId   知识库空间（空=个人默认空间）
     * @param title  标题（空=文件名）
     * @param userId 当前用户
     * @return 每个文件的任务视图
     */
    @RequireKbOwner("kbId")
    @RequireKbRole(value = KbRole.EDITOR, write = true, action = "文档上传导入")
    public List<ImportTaskVO> uploadBatch(List<MultipartFile> files, String kbId, String title, String userId) {
        ensureEnabled();
        String resolved = guard.resolveKbId(kbId, userId);
        if (files == null || files.isEmpty()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "上传文件不能为空");
        }
        if (files.size() > props.effectiveMaxBatchCount()) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "单次批量上传最多 " + props.effectiveMaxBatchCount() + " 个文件，本次 " + files.size());
        }
        long active = taskRepository.countByStatusIn(ImportTaskStatus.ACTIVE);
        if (active >= props.effectiveMaxConcurrentTasks()) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "并发导入任务已达上限 " + props.effectiveMaxConcurrentTasks() + "，请稍后重试");
        }
        if (quotaService != null) {
            long bytes = 0L;
            for (MultipartFile file : files) {
                bytes += Math.max(0L, file.getSize());
            }
            quotaService.checkCanAdd(resolved, files.size(), 0, bytes, userId, null);
        }
        List<ImportTaskVO> out = new ArrayList<>(files.size());
        for (MultipartFile file : files) {
            out.add(accept(file, resolved, title, userId));
        }
        return out;
    }

    /**
     * 死信重推：仅 DEAD 任务可重推，重置重试计数后重新入队。
     *
     * @param taskId 任务 ID
     * @param userId 当前用户
     * @return 任务视图
     */
    @RequireKbOwner("taskId")
    @RequireKbRole(value = KbRole.EDITOR, write = true, action = "死信重推")
    public ImportTaskVO retryDead(Long taskId, String userId) {
        ensureEnabled();
        KbImportTaskEntity task = taskRepository.findById(taskId)
                .orElseThrow(() -> new BizException(ErrorCode.DOC_NOT_FOUND, "导入任务不存在: " + taskId));
        if (task.getStatus() != ImportTaskStatus.DEAD) {
            throw new BizException(ErrorCode.BAD_REQUEST,
                    "仅死信任务可重推，当前状态=" + task.getStatus());
        }
        task.setStatus(ImportTaskStatus.UPLOADED);
        task.setRetryCount(0);
        task.setErrorType(null);
        task.setErrorMsg(null);
        task.setFinishedAt(null);
        task.setUpdatedAt(LocalDateTime.now());
        taskRepository.save(task);
        audit.publish(ImportAuditStatus.RETRY_REPUSH, userId, task.getTraceId(), taskId, task.getKbId(),
                "人工重推死信任务 " + task.getFilename(), 0L);
        dispatch(new ImportTaskMessage(taskId, task.getKbId(), task.getTraceId(), 0, task.getFilename()));
        log.info("[KbImport] 死信重推 taskId={} user={}", taskId, userId);
        return ImportTaskVO.from(task);
    }

    /**
     * 运行态快照（配置 + 计数），用于 /status 与门禁⑤取证。
     *
     * @return 快照
     */
    public Map<String, Object> snapshot() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("enabled", props.isEnabled());
        map.put("mqEnabled", props.isMqEnabled() && rabbitTemplateProvider.getIfAvailable() != null);
        map.put("allowedExtensions", props.normalizedExtensions());
        map.put("maxFileSizeBytes", props.effectiveMaxFileSizeBytes());
        map.put("maxBatchCount", props.effectiveMaxBatchCount());
        map.put("maxConcurrentTasks", props.effectiveMaxConcurrentTasks());
        map.put("maxRetry", props.effectiveMaxRetry());
        map.put("retryBackoffMs", props.getRetryBackoffMs());
        map.put("maxBackoffMs", props.getMaxBackoffMs());
        map.put("deadLetterEnabled", props.isDeadLetterEnabled());
        map.put("activeTasks", taskRepository.countByStatusIn(ImportTaskStatus.ACTIVE));
        map.put("totalTasks", taskRepository.count());
        return map;
    }

    /**
     * 覆盖上传：为已存在文档提交一次新的导入任务（同 docId 覆盖向量，P18 复用）。
     *
     * @param file        新文件
     * @param kbId        知识库空间
     * @param title       标题
     * @param user        操作人
     * @param targetDocId 目标文档 ID（处理器 ensureDoc 复用它，不会新建文档）
     * @return 任务视图
     */
    public ImportTaskVO reimport(MultipartFile file, String kbId, String title, String user, Long targetDocId) {
        ensureEnabled();
        String resolved = guard.resolveKbId(kbId, user);
        return accept(file, resolved, title, user, targetDocId, null);
    }

    /**
     * 已存在于 MinIO 的源文件提交导入（P18 版本回滚复用）：
     * 不再重复上传对象，只建任务并入队，由处理器对同 docId 做增量向量化。
     *
     * @param kbId        知识库空间
     * @param objectName  MinIO 对象名（已存在的源文件/快照物化副本）
     * @param filename    文件名
     * @param contentType 内容类型
     * @param fileSize    文件大小
     * @param title       标题
     * @param user        操作人
     * @param targetDocId 目标文档 ID
     * @param traceId     链路 ID（空则自动生成）
     * @return 任务视图
     */
    public ImportTaskVO submitExisting(String kbId, String objectName, String filename, String contentType,
                                       long fileSize, String title, String user, Long targetDocId, String traceId) {
        ensureEnabled();
        String resolved = guard.resolveKbId(kbId, user);
        String trace = traceId == null || traceId.isBlank() ? IdGenerator.traceId() : traceId;
        KbImportTaskEntity task = newTask(resolved, user, filename, title, trace);
        task.setDocId(targetDocId);
        task.setObjectName(objectName);
        task.setContentType(contentType);
        task.setFileSize(fileSize);
        task.setStatus(ImportTaskStatus.UPLOADED);
        task.setUpdatedAt(LocalDateTime.now());
        task = taskRepository.save(task);
        audit.publish(ImportAuditStatus.UPLOADED, user, trace, task.getId(), resolved,
                "快照/历史源文件提交导入 objectName=" + objectName + " size=" + fileSize, 0L);
        log.info("[KbImport] 现有对象提交导入 taskId={} kbId={} docId={} object={}",
                task.getId(), resolved, targetDocId, objectName);
        dispatch(new ImportTaskMessage(task.getId(), resolved, trace, 0, filename));
        return ImportTaskVO.from(task);
    }

    /** 单个文件：校验 → 建任务 → MinIO → 入队。 */
    private ImportTaskVO accept(MultipartFile file, String kbId, String title, String user) {
        return accept(file, kbId, title, user, null, null);
    }

    /** 单个文件（可指定目标文档与 traceId，供覆盖上传复用）。 */
    private ImportTaskVO accept(MultipartFile file, String kbId, String title, String user,
                                Long targetDocId, String traceIdOverride) {
        String filename = file == null || file.getOriginalFilename() == null
                ? "unnamed" : file.getOriginalFilename();
        String traceId = traceIdOverride == null || traceIdOverride.isBlank()
                ? IdGenerator.traceId() : traceIdOverride;
        String errType = validate(file, filename);
        KbImportTaskEntity task = newTask(kbId, user, filename, title, traceId);
        task.setDocId(targetDocId);
        if (errType != null) {
            task.setStatus(ImportTaskStatus.FAILED);
            task.setErrorType(errType);
            task.setErrorMsg(describeInvalid(errType, file, filename));
            task.setFinishedAt(LocalDateTime.now());
            task = taskRepository.save(task);
            audit.publish(ImportAuditStatus.FAILED, user, traceId, task.getId(), kbId,
                    "前置校验失败（未入队）：" + task.getErrorMsg(), 0L);
            log.warn("[KbImport] 前置校验失败 file={} type={}，任务直接 FAILED（不入 MQ）", filename, errType);
            return ImportTaskVO.from(task);
        }
        task = taskRepository.save(task);

        try {
            byte[] bytes = file.getBytes();
            String objectName = objectName(kbId, task.getId(), filename);
            try (InputStream in = new ByteArrayInputStream(bytes)) {
                minioClient.putObject(PutObjectArgs.builder()
                        .bucket(minioProperties.getBucket())
                        .object(objectName)
                        .stream(in, bytes.length, -1)
                        .contentType(file.getContentType() == null
                                ? "application/octet-stream" : file.getContentType())
                        .build());
            }
            task.setObjectName(objectName);
            task.setContentType(file.getContentType());
            task.setFileSize((long) bytes.length);
            task.setStatus(ImportTaskStatus.UPLOADED);
            task.setUpdatedAt(LocalDateTime.now());
            task = taskRepository.save(task);
            audit.publish(ImportAuditStatus.UPLOADED, user, traceId, task.getId(), kbId,
                    "源文件已存 MinIO 并入队 objectName=" + objectName + " size=" + bytes.length, 0L);
            log.info("[KbImport] 上传入队 taskId={} kbId={} file={} size={} traceId={}",
                    task.getId(), kbId, filename, bytes.length, traceId);
            dispatch(new ImportTaskMessage(task.getId(), kbId, traceId, 0, filename));
            return ImportTaskVO.from(task);
        } catch (Exception e) {
            task.setStatus(ImportTaskStatus.FAILED);
            task.setErrorType("UPLOAD_FAILED");
            task.setErrorMsg(truncate("源文件存储/入队失败: " + e.getMessage(), 1000));
            task.setFinishedAt(LocalDateTime.now());
            task.setUpdatedAt(LocalDateTime.now());
            task = taskRepository.save(task);
            audit.publish(ImportAuditStatus.FAILED, user, traceId, task.getId(), kbId,
                    "上传失败：" + e.getMessage(), 0L);
            log.error("[KbImport] 上传失败 taskId={} file={}: {}", task.getId(), filename, e.getMessage());
            return ImportTaskVO.from(task);
        }
    }

    /** 投递主队列；MQ 关闭时同步处理（降级，不重试）。 */
    private void dispatch(ImportTaskMessage message) {
        RabbitTemplate template = rabbitTemplateProvider.getIfAvailable();
        if (template == null) {
            log.warn("[KbImport] MQ 未启用（ai.kb.import.mq-enabled=false），同步处理 taskId={}", message.taskId());
            processor.handle(message);
            return;
        }
        template.convertAndSend(KbImportMqConstants.EXCHANGE, KbImportMqConstants.MAIN_ROUTING_KEY, message, m -> {
            m.getMessageProperties().setContentType("application/json");
            return m;
        });
    }

    /** 前置校验：返回错误分类，null=通过。 */
    private String validate(MultipartFile file, String filename) {
        if (file == null || file.isEmpty()) {
            return "FILE_EMPTY";
        }
        if (file.getSize() > props.effectiveMaxFileSizeBytes()) {
            return "FILE_TOO_LARGE";
        }
        String ext = extensionOf(filename);
        if (!props.normalizedExtensions().contains(ext)) {
            return "FILE_TYPE_NOT_ALLOWED";
        }
        return null;
    }

    /** 校验失败原因。 */
    private String describeInvalid(String type, MultipartFile file, String filename) {
        return switch (type) {
            case "FILE_EMPTY" -> "文件为空";
            case "FILE_TOO_LARGE" -> "文件超过上限 " + props.effectiveMaxFileSizeBytes() + " 字节（实际 "
                    + (file == null ? 0 : file.getSize()) + "）";
            case "FILE_TYPE_NOT_ALLOWED" -> "文件类型不允许：" + extensionOf(filename)
                    + "（白名单 " + props.normalizedExtensions() + "）";
            default -> type;
        };
    }

    /** 扩展名（小写，无点）。 */
    private String extensionOf(String filename) {
        int idx = filename.lastIndexOf('.');
        return idx < 0 || idx == filename.length() - 1
                ? "" : filename.substring(idx + 1).toLowerCase(Locale.ROOT);
    }

    /** 对象名：kb/{kbId}/{taskId}/{安全文件名}。 */
    private String objectName(String kbId, Long taskId, String filename) {
        String safe = filename.replace('\\', '_').replace('/', '_').replace("..", "_");
        if (safe.length() > MAX_NAME_LEN) {
            safe = safe.substring(safe.length() - MAX_NAME_LEN);
        }
        return "kb/" + kbId + "/" + taskId + "/" + safe;
    }

    /** 新任务实体。 */
    private KbImportTaskEntity newTask(String kbId, String user, String filename, String title, String traceId) {
        LocalDateTime now = LocalDateTime.now();
        KbImportTaskEntity task = new KbImportTaskEntity();
        task.setKbId(kbId);
        task.setOwnerId(user);
        task.setFilename(filename);
        task.setTitle(title == null || title.isBlank() ? filename : title);
        task.setTraceId(traceId);
        task.setStatus(ImportTaskStatus.PENDING);
        task.setRetryCount(0);
        task.setChunkTotal(0);
        task.setChunkDone(0);
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        return task;
    }

    /** 开关校验。 */
    private void ensureEnabled() {
        if (!props.isEnabled()) {
            throw new BizException(ErrorCode.INTERNAL_ERROR,
                    "文档导入功能已关闭（ai.kb.import.enabled=false）");
        }
    }

    /** 截断。 */
    private String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
