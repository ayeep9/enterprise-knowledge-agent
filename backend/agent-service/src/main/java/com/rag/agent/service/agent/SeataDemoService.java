package com.rag.agent.service.agent;

import com.rag.agent.feign.RagDocOpsFeignClient;
import com.rag.common.repository.ApprovalRepository;
import io.seata.spring.annotation.GlobalTransactional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * P4-2 Seata 全局事务演示服务：审批态(agent) + 文档软删(rag) 跨服务强一致
 * ----------------------------------------------------------------------------
 * 边界（TM=agent）：
 *   RM1 agent：更新审批单 reason（本地数据源，undo_log 记录分支）；
 *   RM2 rag  ：经 Feign 调 /internal/doc/{id}/soft-delete（XID 透传，rag 数据源分支）。
 * @GlobalTransactional 包裹两端；任一异常 → TC 协调全局回滚，两端 undo_log 反向补偿。
 *
 * 开关 rag.seata.enabled=true 才装配（默认 false = 不启用 Seata，业务零影响，降级路径）。
 * failAfter=true 用于制造后段失败，实测全局回滚一致性。
 *
 * Demo：静态 token + file 存储 TC；Prod：mTLS + Seata 集群 + db 存储 undo 定期清理。
 */
@Slf4j
@Service
@ConditionalOnProperty(name = "rag.seata.enabled", havingValue = "true")
public class SeataDemoService {

    /** 审批单仓库（RM1：agent 本地写） */
    private final ApprovalRepository approvalRepo;

    /** agent→rag 文档软删 Feign 客户端（RM2：rag 远程写） */
    private final RagDocOpsFeignClient ragDoc;

    public SeataDemoService(ApprovalRepository approvalRepo, RagDocOpsFeignClient ragDoc) {
        this.approvalRepo = approvalRepo;
        this.ragDoc = ragDoc;
    }

    /**
     * 全局事务：先记审批单（RM1），再远程软删文档（RM2）。
     *
     * @param approvalId 审批单 ID（RM1 写）
     * @param docId      文档 ID（RM2 软删）
     * @param userId     操作人
     * @param failAfter  true=rag 分支成功后抛异常，验证全局回滚
     */
    @GlobalTransactional
    public Map<String, Object> globalSoftDelete(Long approvalId, Long docId, String userId, boolean failAfter) {
        // RM1：agent 本地写——给审批单追加 Seata 标记（可在库中观测）
        approvalRepo.updateReason(approvalId, "[seata] 全局事务开始 xid 见日志");
        log.info("[SeataDemo] RM1 agent 分支完成：approvalId={}", approvalId);

        // RM2：经 Feign 远程打 deleted_at（XID 由拦截器透传到 rag 18082）
        // 用单表 UPDATE 的 mark-deleted 而非完整 softDelete：避免 outbox 二次写破坏 AT 快照
        Map<String, Object> ragResult = ragDoc.markDeleted(docId);
        log.info("[SeataDemo] RM2 rag 分支完成：docId={} result={}", docId, ragResult);

        if (failAfter) {
            // 故意在 rag 分支成功后抛异常 → 全局回滚，两端都应撤销
            throw new IllegalStateException("P4-2 故障注入：rag 软删后抛错，触发全局回滚 docId=" + docId);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("approvalId", approvalId);
        out.put("docId", docId);
        out.put("globalStatus", "COMMITTED");
        return out;
    }
}
