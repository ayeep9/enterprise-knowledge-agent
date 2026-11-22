package com.rag.gateway.kb;

import com.rag.common.ApiResponse;
import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.context.UserContext;
import com.rag.kb.retrieval.cache.RetrievalCacheDecorator;
import com.rag.kb.retrieval.cache.audit.CacheAuditPublisher;
import com.rag.kb.retrieval.cache.metric.RetrievalCacheMetrics;
import com.rag.kb.retrieval.cache.preheat.RetrievalPreheatService;
import com.rag.kb.space.aspect.RequireKbRole;
import com.rag.kb.space.rbac.KbRbacService;
import com.rag.kb.space.rbac.KbRole;
import com.rag.kb.config.RetrievalCacheProperties;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 检索缓存管理 API KbRetrievalCacheController（P20，gateway 层）
 * ----------------------------------------------------------------------------
 * GET  /api/kb/retrieval-cache/status              运行态 + 命中率 + 配置（任意登录用户）
 * POST /api/kb/retrieval-cache/invalidate?kbId=    清空单空间缓存（空间 ADMIN/OWNER）
 * POST /api/kb/retrieval-cache/invalidate-all      清空全局缓存（平台 ADMIN）
 * POST /api/kb/retrieval-cache/preheat?kbId=       提交预热任务，body 为 query 字符串数组（空间 ADMIN/OWNER）
 * GET  /api/kb/retrieval-cache/preheat/{taskId}    预热进度（提交者本人/平台 ADMIN）
 *
 * RBAC：复用 P19 {@link RequireKbRole} 切面（READER 无权限 → 403 code=1003 + 审计 SPACE_DENIED）。
 * 开关：ai.kb.retrieval.cache.enabled=false 时管理接口返回 503，status 仍可读（便于灰度观测）。
 * 审计：清空/预热动作写 tool_name=kb-retrieval-cache 的审计行（门禁⑦）。
 * ============================================================================
 */
@RestController
@RequestMapping("/api/kb/retrieval-cache")
public class KbRetrievalCacheController {

    private final RetrievalCacheDecorator decorator;
    private final RetrievalCacheProperties properties;
    private final RetrievalPreheatService preheatService;
    private final RetrievalCacheMetrics metrics;
    private final CacheAuditPublisher auditPublisher;
    private final KbRbacService rbac;

    public KbRetrievalCacheController(RetrievalCacheDecorator decorator,
                                      RetrievalCacheProperties properties,
                                      RetrievalPreheatService preheatService,
                                      RetrievalCacheMetrics metrics,
                                      CacheAuditPublisher auditPublisher,
                                      KbRbacService rbac) {
        this.decorator = decorator;
        this.properties = properties;
        this.preheatService = preheatService;
        this.metrics = metrics;
        this.auditPublisher = auditPublisher;
        this.rbac = rbac;
    }

    /**
     * 缓存运行态（门禁⑤：命中/未命中/失效计数与命中率实时展示）。
     *
     * @return 状态快照
     */
    @GetMapping("/status")
    public ApiResponse<Map<String, Object>> status() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("stats", decorator.stats());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("l1Hits", metrics.l1Hits());
        m.put("l2Hits", metrics.l2Hits());
        m.put("misses", metrics.misses());
        m.put("skipped", metrics.skipped());
        m.put("invalidations", metrics.invalidated());
        m.put("writes", metrics.writes());
        m.put("preheatSuccess", metrics.preheatSuccess());
        m.put("preheatFailure", metrics.preheatFailure());
        m.put("hitRate", metrics.hitRate());
        body.put("metrics", m);
        body.put("preheatEnabled", properties.isPreheatEnabled());
        body.put("mqEnabled", properties.isMqEnabled());
        body.put("auditEnabled", properties.isAuditEnabled());
        return ApiResponse.ok(body);
    }

    /**
     * 清空单空间缓存（门禁⑤：RBAC 拦截 READER）。
     *
     * @param kbId   空间 ID
     * @param reason 原因（可选，进审计）
     * @return 删除 key 数
     */
    @PostMapping("/invalidate")
    @RequireKbRole(value = KbRole.ADMIN, write = true, action = "清空空间检索缓存")
    public ResponseEntity<ApiResponse<Map<String, Object>>> invalidate(
            @RequestParam("kbId") String kbId,
            @RequestParam(value = "reason", required = false) String reason) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        String userId = UserContext.currentUserId();
        long start = System.currentTimeMillis();
        String traceId = "cache-invalidate-" + System.currentTimeMillis();
        int removed = decorator.evictScope(kbId);
        metrics.onInvalidate(removed);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("kbId", kbId);
        body.put("removedKeys", removed);
        body.put("traceId", traceId);
        auditPublisher.publish("INVALIDATE_SPACE", userId, kbId, traceId, true,
                "清空空间缓存 removedKeys=" + removed + ",reason=" + (reason == null ? "" : reason)
                        + ",cost=" + (System.currentTimeMillis() - start) + "ms");
        return ResponseEntity.ok(ApiResponse.ok(body));
    }

    /**
     * 清空全局缓存（仅平台 ADMIN）。
     *
     * @return 删除 key 数
     */
    @PostMapping("/invalidate-all")
    public ResponseEntity<ApiResponse<Map<String, Object>>> invalidateAll() {
        if (!properties.isEnabled()) {
            return disabled();
        }
        String userId = UserContext.currentUserId();
        if (!rbac.isPlatformAdmin(userId)) {
            throw new BizException(ErrorCode.FORBIDDEN, "清空全局检索缓存需要平台管理员权限");
        }
        String traceId = "cache-clear-" + System.currentTimeMillis();
        int removed = decorator.clearAll();
        metrics.onInvalidate(removed);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("removedKeys", removed);
        body.put("traceId", traceId);
        auditPublisher.publish("INVALIDATE_ALL", userId, "all", traceId, true,
                "清空全局缓存 removedKeys=" + removed);
        return ResponseEntity.ok(ApiResponse.ok(body));
    }

    /**
     * 提交预热任务（门禁④）。
     *
     * @param kbId    空间 ID
     * @param queries 查询列表（JSON 数组）
     * @return 任务快照
     */
    @PostMapping("/preheat")
    @RequireKbRole(value = KbRole.ADMIN, write = true, action = "提交检索缓存预热")
    public ResponseEntity<ApiResponse<RetrievalPreheatService.PreheatTask>> preheat(
            @RequestParam("kbId") String kbId,
            @RequestBody List<String> queries) {
        if (!properties.isEnabled()) {
            return disabled();
        }
        String userId = UserContext.currentUserId();
        String traceId = "cache-preheat-" + System.currentTimeMillis();
        try {
            RetrievalPreheatService.PreheatTask task = preheatService.submit(kbId, queries);
            auditPublisher.publish("PREHEAT_SUBMIT", userId, kbId, traceId, true,
                    "提交预热 taskId=" + task.taskId() + ",queries=" + (queries == null ? 0 : queries.size()));
            return ResponseEntity.ok(ApiResponse.ok(task));
        } catch (RuntimeException e) {
            auditPublisher.publish("PREHEAT_FAILED", userId, kbId, traceId, false,
                    "预热提交失败: " + e.getMessage());
            throw e;
        }
    }

    /**
     * 查询预热进度（门禁④）。
     *
     * @param taskId 任务 ID
     * @return 任务快照（不存在 404）
     */
    @GetMapping("/preheat/{taskId}")
    public ResponseEntity<ApiResponse<RetrievalPreheatService.PreheatTask>> preheatStatus(
            @PathVariable("taskId") String taskId) {
        return preheatService.status(taskId)
                .map(t -> ResponseEntity.ok(ApiResponse.ok(t)))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(ApiResponse.fail(9998, "预热任务不存在或已过期: " + taskId)));
    }

    /** 开关关闭时统一 503。 */
    private <T> ResponseEntity<ApiResponse<T>> disabled() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(ApiResponse.fail(9999, "检索缓存已关闭（ai.kb.retrieval.cache.enabled=false）"));
    }
}
