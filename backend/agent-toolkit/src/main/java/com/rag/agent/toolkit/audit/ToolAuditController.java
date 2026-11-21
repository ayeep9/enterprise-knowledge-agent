package com.rag.agent.toolkit.audit;

import com.rag.agent.toolkit.config.ToolProperties;
import com.rag.agent.toolkit.ratelimit.RateLimitRouter;
import com.rag.common.ApiResponse;
import com.rag.common.context.UserContext;
import com.rag.common.repository.UserRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 工具审计查询接口 ToolAuditController（P12）
 * ----------------------------------------------------------------------------
 *   GET /internal/tool-audit/list   : 分页查询（userId/toolName/success/from/to/page/size）
 *   GET /internal/tool-audit/status : 审计开关/计数 + 限流实现模式（排障）
 *
 * 鉴权与数据边界：
 *   - 网关内部鉴权 X-Internal-Token 由 InternalAuthFilter 统一校验；
 *   - 当前用户来自 UserContext（X-Auth-Token）；普通成员只能查自己，
 *     管理员（users.role=ADMIN）可查全量；非管理员传入的 userId 被忽略；
 *   - 关闭 ai.agent.toolkit.audit.query-enabled → 503，接口不可用（热生效）。
 * 输出统一 ToolAuditVO 二次脱敏，不返回数据库实体。
 * ============================================================================
 */
@RestController
@RequestMapping("/internal/tool-audit")
public class ToolAuditController {

    private final ToolAuditService service;

    private final ToolProperties properties;

    private final ObjectProvider<UserRepository> users;

    private final ObjectProvider<RateLimitRouter> rateLimitRouter;

    /**
     * 构造控制器。
     *
     * @param service         审计服务
     * @param properties      配置
     * @param users           用户仓库（判定管理员；可空）
     * @param rateLimitRouter 限流门面（可空）
     */
    public ToolAuditController(ToolAuditService service, ToolProperties properties,
                               ObjectProvider<UserRepository> users,
                               ObjectProvider<RateLimitRouter> rateLimitRouter) {
        this.service = service;
        this.properties = properties;
        this.users = users;
        this.rateLimitRouter = rateLimitRouter;
    }

    /**
     * 分页查询审计记录。
     *
     * @param userId   目标用户（仅管理员生效）
     * @param toolName 工具名
     * @param success  结果过滤
     * @param sessionId 会话过滤（P13）
     * @param from     起始时间
     * @param to       结束时间
     * @param page     页码（0 起）
     * @param size     每页条数
     * @return 分页数据
     */
    @GetMapping("/list")
    public ResponseEntity<ApiResponse<Map<String, Object>>> list(
            @RequestParam(required = false) String userId,
            @RequestParam(required = false) String toolName,
            @RequestParam(required = false) Boolean success,
            @RequestParam(required = false) Long sessionId,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        if (!properties.getAudit().isQueryEnabled()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(ApiResponse.fail(503, "审计查询接口已被配置关闭（ai.agent.toolkit.audit.query-enabled=false）"));
        }
        String current = UserContext.currentUserId();
        boolean admin = isAdmin(current);
        ToolAuditQuery query = new ToolAuditQuery();
        query.setUserId(userId);
        query.setToolName(toolName);
        query.setSuccess(success);
        query.setSessionId(sessionId);
        query.setFrom(from);
        query.setTo(to);
        query.setPage(page);
        query.setSize(size);
        try {
            Map<String, Object> data = service.search(query, current, admin);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("admin", admin);
            meta.put("scope", admin ? "ALL" : "SELF");
            meta.put("currentUser", current);
            data.put("meta", meta);
            return ResponseEntity.ok(ApiResponse.ok(data));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(ApiResponse.fail(400, ex.getMessage()));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(ApiResponse.fail(503, ex.getMessage()));
        }
    }

    /**
     * 审计 + 限流运行态。
     *
     * @return 状态
     */
    @GetMapping("/status")
    public ApiResponse<Map<String, Object>> status() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("audit", service.status());
        RateLimitRouter router = rateLimitRouter.getIfAvailable();
        data.put("rateLimit", router == null ? Map.of("mode", "memory(no-router)") : router.status());
        return ApiResponse.ok(data);
    }

    /**
     * 是否管理员（users.role=ADMIN）。
     *
     * @param userId 用户 ID
     * @return true=管理员
     */
    private boolean isAdmin(String userId) {
        UserRepository repository = users.getIfAvailable();
        if (repository == null || userId == null) {
            return false;
        }
        return repository.findById(userId)
                .map(u -> "ADMIN".equalsIgnoreCase(u.getRole()))
                .orElse(false);
    }
}
