package com.rag.agent.toolkit.tools;

import com.rag.agent.toolkit.annotation.RagTool;
import com.rag.agent.toolkit.annotation.RagToolParam;
import com.rag.agent.toolkit.error.ToolErrorType;
import com.rag.agent.toolkit.error.ToolExecutionException;
import com.rag.common.entity.DocEntity;
import com.rag.common.repository.DocumentRepository;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 示例工具 1：文档元信息查询 DocumentMetaTool（P11）
 * ----------------------------------------------------------------------------
 * 演示「注解声明 → 注册中心自动发现 → 切面校验/权限/限流 → 结果回传模型」：
 *   - {@code @Tool} 提供标准能力描述与入参 Schema（LangChain4j 原生解析）；
 *   - {@code @RagTool} 声明 doc:read 权限与 30 次/分钟限流；
 *   - 权限判定复用 doc_permission 表 + documents.owner_id（见 ToolPermissionEvaluator）。
 *
 * 返回值：成功为 JSON 字符串（模型可直接阅读）；文档不存在抛业务语义异常，
 * 由执行器包装为 BUSINESS_ERROR 错误 JSON 回传模型。
 * ============================================================================
 */
@Component
public class DocumentMetaTool {

    private final DocumentRepository documents;

    /**
     * 构造工具。
     *
     * @param documents 文档仓库
     */
    public DocumentMetaTool(DocumentRepository documents) {
        this.documents = documents;
    }

    /**
     * 查询文档元信息。
     *
     * @param docId 文档 ID
     * @return JSON：docId/title/filename/ownerId/status/chunkCount/createdAt/deleted
     */
    @Tool("查询知识库文档的元信息（标题、上传者、处理状态、分片数、是否在回收站）")
    @RagTool(permission = "doc:read", rateLimitPerMinute = 30, redactFields = {"ownerId"})
    public String queryDocument(@P("文档 ID") Long docId) {
        if (docId == null || docId <= 0) {
            throw new ToolExecutionException("queryDocument", ToolErrorType.INVALID_ARGUMENT,
                    "docId 必须是正整数");
        }
        DocEntity doc = documents.findById(docId).orElse(null);
        if (doc == null) {
            throw new ToolExecutionException("queryDocument", ToolErrorType.BUSINESS_ERROR,
                    "文档不存在：docId=" + docId);
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("docId", doc.getDocId());
        meta.put("title", doc.getTitle());
        meta.put("filename", doc.getFilename());
        meta.put("ownerId", doc.getOwnerId());
        meta.put("status", doc.getStatus());
        meta.put("chunkCount", doc.getChunkCount());
        meta.put("createdAt", doc.getCreatedAt());
        meta.put("deleted", doc.getDeletedAt() != null);
        StringBuilder sb = new StringBuilder("{");
        int i = 0;
        for (Map.Entry<String, Object> e : meta.entrySet()) {
            if (i++ > 0) {
                sb.append(',');
            }
            sb.append('"').append(e.getKey()).append("\":");
            Object v = e.getValue();
            if (v == null) {
                sb.append("null");
            } else if (v instanceof Number || v instanceof Boolean) {
                sb.append(v);
            } else {
                sb.append('"').append(escape(String.valueOf(v))).append('"');
            }
        }
        return sb.append('}').toString();
    }

    /**
     * JSON 字符串转义。
     *
     * @param s 原文
     * @return 转义文本
     */
    private String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
