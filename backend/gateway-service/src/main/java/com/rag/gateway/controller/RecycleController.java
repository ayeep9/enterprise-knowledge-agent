package com.rag.gateway.controller;

import com.rag.common.ApiResponse;
import com.rag.common.PageResult;
import com.rag.common.context.UserContext;
import com.rag.common.dto.response.DocDTO;
import com.rag.common.dto.response.RecycleDTO;
import com.rag.gateway.doc.DocOpsPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * ============================================================================
 * 回收站控制器 RecycleController（P3 项9：/api/recycle*，全部走 X-Auth-Token 鉴权）
 * ----------------------------------------------------------------------------
 * 端点：
 *   GET  /api/recycle              当前用户可见的软删除文档列表（分页）
 *   POST /api/recycle/{docId}/restore   恢复（重新索引，检索与列表重新可见）
 *   POST /api/recycle/{docId}/purge     彻底删除（MinIO+MySQL+权限行，不可恢复）
 *
 * 鉴权：与 /api/docs 同一套 UserContextFilter（无 token → HTTP 401）。
 * owner 校验在 DocService 内执行（仅 owner 可 restore/purge 自己的文档）。
 */
@Slf4j
@RestController
@RequestMapping("/api/recycle")
public class RecycleController {

    /** 文档调用端口（P4-1：local DocService / openfeign 远程 rag-rag 18082） */
    private final DocOpsPort docOps;

    /**
     * Spring 构造注入。
     *
     * @param docOps 文档调用端口
     */
    public RecycleController(DocOpsPort docOps) {
        this.docOps = docOps;
    }

    /**
     * 回收站列表（当前用户自己上传、已软删的文档）。
     *
     * @param limit  分页大小（默认 20，最大 100）
     * @param offset 偏移（默认 0）
     * @return 分页结果（records + total）
     */
    @GetMapping
    public ApiResponse<PageResult<RecycleDTO>> list(
            @RequestParam(value = "limit", defaultValue = "20") int limit,
            @RequestParam(value = "offset", defaultValue = "0") int offset) {
        String uid = UserContext.currentUserId();
        List<RecycleDTO> records = docOps.listRecycle(uid, limit, offset);
        long total = docOps.countRecycle(uid);
        int size = Math.max(1, Math.min(limit, 100));
        return ApiResponse.ok(PageResult.of(records, total, offset / size + 1, size));
    }

    /**
     * 恢复文档：置 deleted_at=NULL + 重新 embedding/重插 Milvus/重建 BM25。
     *
     * @param docId 文档 ID
     * @return 恢复后的文档 DTO
     */
    @PostMapping("/{docId}/restore")
    public ApiResponse<DocDTO> restore(@PathVariable Long docId) {
        String uid = UserContext.currentUserId();
        return ApiResponse.ok(docOps.restore(docId, uid));
    }

    /**
     * 彻底删除：删 MinIO 对象 + MySQL 行（含权限行），不可恢复。
     *
     * @param docId 文档 ID
     * @return 空
     */
    @PostMapping("/{docId}/purge")
    public ApiResponse<Void> purge(@PathVariable Long docId) {
        String uid = UserContext.currentUserId();
        docOps.purge(docId, uid);
        return ApiResponse.ok();
    }
}
