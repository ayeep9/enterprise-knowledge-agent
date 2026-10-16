package com.rag.agent.service.tool;

import com.rag.agent.service.doc.DocService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 删除文档高危工具 DeleteDocTool（P3：isHighRisk=true，HITL 演示载体）
 * ----------------------------------------------------------------------------
 * P3 项9 行为变更：审批通过后执行的不再是硬删，而是软删除——
 *   DocService.softDelete：事务内写 outbox(PENDING) + 置 documents.deleted_at
 *     → 删 Milvus 切片 + BM25 索引（检索不可见）→ outbox SUCCEEDED；
 *     MinIO 原文件保留，文档进入回收站（默认保留 7 天），可恢复或彻底删除。
 *
 * 安全设计：
 *   - isHighRisk()=true，MainAgent 路由到 HumanApprovalService 挂起审批；
 *   - approvalReason() 说明删除影响范围，随审批单展示给审批人；
 *   - owner 校验仍在 DocService.softDelete 内执行（__userId 由 MainAgent/审批恢复注入）。
 *
 * 演示代码（Demo）：审批恢复后同步执行软删除，无二次确认；
 * 生产推荐写法（Prod）：
 *   - 彻底删除（purge）仍需二次审批；软删失败时 outbox FAILED 由定时任务补偿重试；
 *   - 删除结果发审计通知到安全员。
 */
@Slf4j
@Component
public class DeleteDocTool implements Tool {

    /** 文档服务（复用其软删除 + 回收站链路） */
    private final DocService docService;

    /**
     * Spring 构造注入。
     *
     * @param docService 文档服务
     */
    public DeleteDocTool(DocService docService) {
        this.docService = docService;
    }

    /** 工具名（高危，HITL 审批动作名 = delete_doc） */
    @Override
    public String name() {
        return "delete_doc";
    }

    /** 工具描述（模型/演示路由识别用） */
    @Override
    public String description() {
        return "删除指定文档（高危操作：将文档移入回收站，其知识库切片与原文件保留 "
                + "rag.recycle.retention-days 天，期内可恢复；彻底删除需人工审批后执行）。参数 docId 为文档 ID。";
    }

    /** 参数 schema */
    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("docId", Map.of("type", "integer", "description", "要删除的文档 ID"));
        return p;
    }

    /**
     * 执行软删除（审批通过后由 HumanApprovalService 调用）。
     *
     * @param args {docId: 文档ID, __userId: 当前用户（MainAgent/审批恢复注入）}
     * @return 执行结果文本（P3 项9：话术改为「已移入回收站」）
     * @throws Exception 执行异常（owner 校验失败/存储失败，由调用方转坏例）
     */
    @Override
    public String execute(Map<String, Object> args) throws Exception {
        Object raw = args.get("docId");
        if (raw == null) {
            throw new IllegalArgumentException("参数缺失：需要 docId");
        }
        long docId = ((Number) raw).longValue();
        Object uid = args.get("__userId");
        String userId = uid == null ? null : String.valueOf(uid);
        log.info("[DeleteDocTool] 审批通过执行软删除 docId={}, by user={}", docId, userId);
        docService.softDelete(docId, userId);
        // P3 项9：话术变更——不再说「已彻底删除」，明确软删除语义（保留期可恢复/purge 彻底删）
        return "文档 docId=" + docId + " 已移入回收站（默认保留 7 天，期间可通过 "
                + "POST /api/recycle/" + docId + "/restore 恢复，或 /purge 彻底删除）。"
                + "Milvus 切片与 BM25 索引已移除（检索不可见），MinIO 原文件已保留。";
    }

    /**
     * 高危标记（契约 §5：true → 走 HITL 人工审批）。
     *
     * @return true
     */
    @Override
    public boolean isHighRisk() {
        return true;
    }

    /**
     * 审批理由（随审批单 target/reason 展示）。
     *
     * @return 审批说明
     */
    @Override
    public String approvalReason() {
        return "删除文档将把知识库切片（向量+BM25）置为不可见、文档移入回收站（默认保留 7 天），"
                + "保留期内可恢复；超过保留期将被自动彻底删除，请确认影响范围后审批。";
    }
}
