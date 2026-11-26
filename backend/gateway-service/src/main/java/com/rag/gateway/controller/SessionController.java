package com.rag.gateway.controller;

import com.rag.common.ApiResponse;
import com.rag.common.context.UserContext;
import com.rag.common.dto.request.CreateSessionRequest;
import com.rag.common.dto.response.MessageDTO;
import com.rag.common.dto.response.SessionDTO;
import com.rag.common.session.SessionService;
import com.rag.common.tenant.TenantContext;
import com.rag.gateway.tenant.TenantQuotaService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * ============================================================================
 * 会话控制器（契约 §6：/api/sessions*；P1 项1：身份收敛）
 * ----------------------------------------------------------------------------
 * P1 变更：
 *   - create 的请求体不再接受 userId（从认证上下文解析）；
 *   - list/messages/delete 不再接受 ?userId= 查询参数。
 */
@RestController
@RequestMapping("/api/sessions")
public class SessionController {

    /** 会话服务 */
    private final SessionService sessionService;

    /**
     * Spring 构造注入。
     *
     * @param sessionService 会话服务
     */
    public SessionController(SessionService sessionService) {
        this.sessionService = sessionService;
    }

    /**
     * 创建会话。
     *
     * @param req { title? }（userId 字段已废弃，从认证上下文取）
     * @return 会话 DTO
     */
    @PostMapping
    public ApiResponse<SessionDTO> create(@RequestBody(required = false) CreateSessionRequest req) {
        // P1 项1：会话归属 = 认证上下文用户；body 里的 userId 一律忽略（不能冒名）
        String uid = UserContext.currentUserId();
        TenantQuotaService quota = TenantQuotaService.get();
        if (quota != null) {
            quota.checkSession(TenantContext.currentTenant());
        }
        String title = req == null ? null : req.getTitle();
        return ApiResponse.ok(sessionService.createSession(uid, title));
    }

    /**
     * 列出当前认证用户的会话。
     *
     * @return 会话列表
     */
    @GetMapping
    public ApiResponse<List<SessionDTO>> list() {
        String uid = UserContext.currentUserId();
        return ApiResponse.ok(sessionService.listSessions(uid));
    }

    /**
     * 列出会话消息（校验会话归属当前认证用户）。
     *
     * @param sessionId 会话 ID
     * @return 消息列表
     */
    @GetMapping("/{sessionId}/messages")
    public ApiResponse<List<MessageDTO>> messages(@PathVariable Long sessionId) {
        String uid = UserContext.currentUserId();
        return ApiResponse.ok(sessionService.listMessages(sessionId, uid));
    }

    /**
     * 删除会话（校验归属）。
     *
     * @param sessionId 会话 ID
     * @return 空
     */
    @DeleteMapping("/{sessionId}")
    public ApiResponse<Void> delete(@PathVariable Long sessionId) {
        String uid = UserContext.currentUserId();
        sessionService.deleteSession(sessionId, uid);
        return ApiResponse.ok();
    }
}
