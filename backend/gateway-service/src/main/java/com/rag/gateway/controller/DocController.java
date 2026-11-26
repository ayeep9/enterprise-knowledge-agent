package com.rag.gateway.controller;

import com.rag.common.ApiResponse;
import com.rag.common.context.UserContext;
import com.rag.common.dto.response.DocDTO;
import com.rag.common.tenant.TenantContext;
import com.rag.common.tenant.TenantGuard;
import com.rag.gateway.doc.DocOpsPort;
import com.rag.gateway.tenant.TenantQuotaService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/**
 * ============================================================================
 * 文档控制器（契约 §6：/api/docs*；P1 项1：身份收敛）
 * ----------------------------------------------------------------------------
 * 鉴权：当前用户一律从认证上下文解析（UserContextFilter：X-Auth-Token 优先，
 *      @Deprecated X-User-Id 回退）。
 * P1 变更：list/delete 不再接受 ?userId= 查询参数（客户端不能再指定他人身份）；
 * P1 项2：upload 在 DocService 内做扩展名白名单 + MIME 双检 + 大小/空文件校验。
 */
@RestController
@RequestMapping("/api/docs")
public class DocController {

    /** 文档调用端口（P4-1：local DocService / openfeign 远程 rag-rag 18082） */
    private final DocOpsPort docOps;

    /**
     * Spring 构造注入。
     *
     * @param docOps 文档调用端口
     */
    public DocController(DocOpsPort docOps) {
        this.docOps = docOps;
    }

    /**
     * 上传文档（multipart：file 必填，title 可选）。
     *
     * @param file  文档文件
     * @param title 标题（可选）
     * @return 文档 DTO（同步完成则 status=PROCESSED）
     */
    @PostMapping("/upload")
    public ApiResponse<DocDTO> upload(@RequestPart("file") MultipartFile file,
                                       @RequestParam(value = "title", required = false) String title) {
        // 当前上传者 = 认证上下文用户（不再接受任何客户端传参）
        String userId = UserContext.currentUserId();
        TenantQuotaService quota = TenantQuotaService.get();
        if (quota != null) {
            quota.checkDoc(TenantContext.currentTenant());
        }
        return ApiResponse.ok(docOps.upload(file, title, userId));
    }

    /**
     * 列出文档（按当前认证用户 owner 过滤）。
     *
     * @return 文档列表
     */
    @GetMapping
    public ApiResponse<List<DocDTO>> list() {
        // P1 项1：删除 ?userId= 参数，身份只能来自认证上下文
        String uid = UserContext.currentUserId();
        return ApiResponse.ok(docOps.list(uid));
    }

    /**
     * 删除文档（P3 项9：统一改为软删除——移入回收站，保留期内可恢复，不再硬删）。
     * 仅当前认证用户为 owner 时可删；彻底删除走 POST /api/recycle/{docId}/purge。
     *
     * @param docId 文档 ID
     * @return 空
     */
    @DeleteMapping("/{docId}")
    public ApiResponse<Void> delete(@PathVariable Long docId) {
        // P1 项1：删除 ?userId= 参数，身份只能来自认证上下文
        String uid = UserContext.currentUserId();
        // P30：跨租户删除在进入业务层前显式拦截（403 + cross_tenant_block 指标），不依赖 @TenantId 过滤后的“不存在”
        TenantGuard guard = TenantGuard.get();
        if (guard != null) {
            guard.checkDoc(docId);
        }
        docOps.softDelete(docId, uid);
        return ApiResponse.ok();
    }
}
