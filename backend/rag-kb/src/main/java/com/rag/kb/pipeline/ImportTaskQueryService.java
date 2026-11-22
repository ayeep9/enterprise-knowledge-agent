package com.rag.kb.pipeline;

import com.rag.agent.toolkit.audit.ImportAuditStatus;
import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.kb.audit.ImportAuditPublisher;
import com.rag.kb.entity.ImportTaskStatus;
import com.rag.kb.entity.KbImportTaskEntity;
import com.rag.kb.pipeline.aspect.KbSpaceGuard;
import com.rag.kb.pipeline.dto.ImportTaskVO;
import com.rag.kb.repository.KbImportTaskRepository;
import jakarta.persistence.criteria.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * ============================================================================
 * 导入任务查询 ImportTaskQueryService（P17）
 * ----------------------------------------------------------------------------
 * 列表：普通用户强制 owner=自己（无法通过 kbId 参数越权查看他人任务）；
 *      ADMIN 可看全量（scope=ALL）。支持 kbId / status / traceId 过滤与分页。
 * 详情：非 owner 且非 ADMIN → 审计 DENIED + 403（门禁④）。
 * ============================================================================
 */
@Service
public class ImportTaskQueryService {

    private static final Logger log = LoggerFactory.getLogger(ImportTaskQueryService.class);

    private final KbImportTaskRepository taskRepository;

    private final KbSpaceGuard guard;

    private final ImportAuditPublisher audit;

    /**
     * Spring 构造注入。
     *
     * @param taskRepository 任务仓库
     * @param guard          空间守卫（ADMIN 判定）
     * @param audit          导入审计
     */
    public ImportTaskQueryService(KbImportTaskRepository taskRepository, KbSpaceGuard guard,
                                  ImportAuditPublisher audit) {
        this.taskRepository = taskRepository;
        this.guard = guard;
        this.audit = audit;
    }

    /**
     * 分页查询任务。
     *
     * @param user    当前用户
     * @param kbId    知识库过滤（可空）
     * @param status  状态过滤（可空）
     * @param traceId 链路过滤（可空）
     * @param page    页码（0 起）
     * @param size    每页条数
     * @param maxSize 每页上限
     * @return 分页结果
     */
    public Map<String, Object> list(String user, String kbId, String status, String traceId,
                                    int page, int size, int maxSize) {
        boolean admin = guard.isAdmin(user);
        int pageSize = Math.max(1, Math.min(size <= 0 ? 20 : size, Math.max(1, maxSize)));
        Specification<KbImportTaskEntity> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (!admin) {
                predicates.add(cb.equal(root.get("ownerId"), user));
            }
            if (kbId != null && !kbId.isBlank()) {
                predicates.add(cb.equal(root.get("kbId"), kbId.trim()));
            }
            if (status != null && !status.isBlank()) {
                ImportTaskStatus parsed = parseStatus(status);
                if (parsed != null) {
                    predicates.add(cb.equal(root.get("status"), parsed));
                }
            }
            if (traceId != null && !traceId.isBlank()) {
                predicates.add(cb.equal(root.get("traceId"), traceId.trim()));
            }
            return predicates.isEmpty() ? cb.conjunction() : cb.and(predicates.toArray(new Predicate[0]));
        };
        Page<KbImportTaskEntity> result = taskRepository.findAll(spec,
                PageRequest.of(Math.max(0, page), pageSize, Sort.by(Sort.Direction.DESC, "id")));
        List<ImportTaskVO> items = new ArrayList<>(result.getContent().size());
        for (KbImportTaskEntity e : result.getContent()) {
            items.add(ImportTaskVO.from(e));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scope", admin ? "ALL" : "SELF");
        out.put("page", result.getNumber());
        out.put("size", result.getSize());
        out.put("total", result.getTotalElements());
        out.put("pages", result.getTotalPages());
        out.put("items", items);
        return out;
    }

    /**
     * 查询任务详情（含失败原因/重试次数/分片数）。
     *
     * @param taskId 任务 ID
     * @param user   当前用户
     * @return 任务视图
     */
    public ImportTaskVO get(Long taskId, String user) {
        KbImportTaskEntity task = taskRepository.findById(taskId)
                .orElseThrow(() -> new BizException(ErrorCode.DOC_NOT_FOUND, "导入任务不存在: " + taskId));
        if (!task.getOwnerId().equals(user) && !guard.isAdmin(user)) {
            log.warn("[KbImport] 越权查询任务 user={} taskId={} owner={}", user, taskId, task.getOwnerId());
            audit.publish(ImportAuditStatus.DENIED, user, task.getTraceId(), taskId, task.getKbId(),
                    "越权查询他人导入任务", 0L);
            throw new KbAccessDeniedException("无权访问他人的导入任务");
        }
        return ImportTaskVO.from(task);
    }

    /** 宽松解析状态（非法值忽略）。 */
    private ImportTaskStatus parseStatus(String raw) {
        try {
            return ImportTaskStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
