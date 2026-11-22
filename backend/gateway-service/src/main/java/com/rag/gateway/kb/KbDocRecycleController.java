package com.rag.gateway.kb;

import com.rag.common.ApiResponse;
import com.rag.common.context.UserContext;
import com.rag.kb.config.RecycleProperties;
import com.rag.kb.recycle.KbDocRecycleService;
import com.rag.kb.recycle.dto.RecycleItemVO;
import com.rag.kb.recycle.dto.SnapshotVO;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 回收站 / 版本快照 API KbDocRecycleController（P18，gateway 层）
 * ----------------------------------------------------------------------------
 * POST   /api/kb/recycle/{docId}                   软删除（移入回收站）
 * GET    /api/kb/recycle                           回收站分页列表（kbId/page/size）
 * POST   /api/kb/recycle/{docId}/restore           恢复
 * DELETE /api/kb/recycle/{docId}                   彻底删除（双索引原子清理）
 * POST   /api/kb/recycle/{docId}/clean-retry       索引清理失败重试
 * GET    /api/kb/recycle/status                    运行态快照（配置/计数）
 * GET    /api/kb/docs/{docId}/snapshots            版本快照列表
 * POST   /api/kb/docs/{docId}/overwrite            覆盖上传（自动生成快照 + 增量向量化）
 * POST   /api/kb/docs/{docId}/snapshots/{snapshotId}/rollback  回滚到指定版本
 *
 * 身份取认证上下文；文档级权限由 KbDocPermissionAspect（@RequireKbDocOwner）拦为 403。
 * ai.kb.recycle.enabled=false（Nacos 热刷新）时写操作返回 503，status 仍可读。
 * ============================================================================
 */
@RestController
@RequestMapping("/api/kb")
public class KbDocRecycleController {

    private final KbDocRecycleService recycleService;
    private final RecycleProperties properties;

    public KbDocRecycleController(KbDocRecycleService recycleService, RecycleProperties properties) {
        this.recycleService = recycleService;
        this.properties = properties;
    }

    /**
     * 软删除：文档移入回收站。
     *
     * @param docId 文档 ID
     * @param kbId  知识库空间（可空=个人默认空间）
     * @return 回收站项
     */
    @PostMapping("/recycle/{docId}")
    public ResponseEntity<ApiResponse<RecycleItemVO>> recycle(
            @PathVariable("docId") Long docId,
            @RequestParam(value = "kbId", required = false) String kbId) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        String userId = UserContext.currentUserId();
        return ResponseEntity.ok(ApiResponse.ok(recycleService.softDelete(docId, kbId, userId)));
    }

    /**
     * 回收站分页列表。
     *
     * @param kbId 知识库空间（可空=个人默认空间）
     * @param page 页码（0 起）
     * @param size 每页条数
     * @return 列表 + 总数
     */
    @GetMapping("/recycle")
    public ApiResponse<Map<String, Object>> list(
            @RequestParam(value = "kbId", required = false) String kbId,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        String userId = UserContext.currentUserId();
        List<RecycleItemVO> items = recycleService.list(kbId, userId, page, size);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("total", recycleService.count(kbId, userId));
        body.put("page", Math.max(0, page));
        body.put("size", Math.max(1, Math.min(properties.effectiveMaxBatch(), size)));
        return ApiResponse.ok(body);
    }

    /**
     * 恢复：从回收站恢复文档并重建索引。
     *
     * @param docId 文档 ID
     * @param kbId  知识库空间
     * @return 回收站项
     */
    @PostMapping("/recycle/{docId}/restore")
    public ResponseEntity<ApiResponse<RecycleItemVO>> restore(
            @PathVariable("docId") Long docId,
            @RequestParam(value = "kbId", required = false) String kbId) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        String userId = UserContext.currentUserId();
        return ResponseEntity.ok(ApiResponse.ok(recycleService.restore(docId, kbId, userId)));
    }

    /**
     * 彻底删除：双索引成对清理后删元数据与源文件。
     *
     * @param docId 文档 ID
     * @param kbId  知识库空间
     * @return 删除摘要
     */
    @DeleteMapping("/recycle/{docId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> purge(
            @PathVariable("docId") Long docId,
            @RequestParam(value = "kbId", required = false) String kbId) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        String userId = UserContext.currentUserId();
        return ResponseEntity.ok(ApiResponse.ok(recycleService.purge(docId, kbId, userId)));
    }

    /**
     * 索引清理重试（CLEAN_FAILED → CLEAN）。
     *
     * @param docId 文档 ID
     * @param kbId  知识库空间
     * @return 最新回收站项
     */
    @PostMapping("/recycle/{docId}/clean-retry")
    public ResponseEntity<ApiResponse<RecycleItemVO>> cleanRetry(
            @PathVariable("docId") Long docId,
            @RequestParam(value = "kbId", required = false) String kbId) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        String userId = UserContext.currentUserId();
        return ResponseEntity.ok(ApiResponse.ok(recycleService.cleanRetry(docId, kbId, userId)));
    }

    /**
     * 回收站运行态快照。
     *
     * @return 快照
     */
    @GetMapping("/recycle/status")
    public ApiResponse<Map<String, Object>> status() {
        return ApiResponse.ok(recycleService.status());
    }

    /**
     * 版本快照列表。
     *
     * @param docId 文档 ID
     * @return 快照列表
     */
    @GetMapping("/docs/{docId}/snapshots")
    public ApiResponse<List<SnapshotVO>> snapshots(@PathVariable("docId") Long docId) {
        String userId = UserContext.currentUserId();
        return ApiResponse.ok(recycleService.snapshots(docId, userId));
    }

    /**
     * 覆盖上传：自动为当前版本生成快照并提交增量向量化。
     *
     * @param docId 文档 ID
     * @param kbId  知识库空间
     * @param file  新文件（part 名 file）
     * @return 快照 + 任务
     */
    @PostMapping("/docs/{docId}/overwrite")
    public ResponseEntity<ApiResponse<Map<String, Object>>> overwrite(
            @PathVariable("docId") Long docId,
            @RequestParam(value = "kbId", required = false) String kbId,
            @RequestPart("file") MultipartFile file) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        String userId = UserContext.currentUserId();
        return ResponseEntity.ok(ApiResponse.ok(recycleService.overwrite(docId, kbId, userId, file)));
    }

    /**
     * 回滚到指定快照：先快照当前版本，再物化目标快照并增量向量化。
     *
     * @param docId      文档 ID
     * @param snapshotId 目标快照 ID
     * @param kbId       知识库空间
     * @return 回滚摘要
     */
    @PostMapping("/docs/{docId}/snapshots/{snapshotId}/rollback")
    public ResponseEntity<ApiResponse<Map<String, Object>>> rollback(
            @PathVariable("docId") Long docId,
            @PathVariable("snapshotId") Long snapshotId,
            @RequestParam(value = "kbId", required = false) String kbId) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        String userId = UserContext.currentUserId();
        return ResponseEntity.ok(ApiResponse.ok(recycleService.rollback(docId, kbId, snapshotId, userId)));
    }

    /** 开关关闭时的统一 503 响应。 */
    private <T> ResponseEntity<ApiResponse<T>> disabled() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(ApiResponse.fail(9999, "回收站功能已关闭（ai.kb.recycle.enabled=false）"));
    }
}
