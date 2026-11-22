package com.rag.gateway.stream;

import com.rag.bridge.langchain4j.stream.StreamRouteProperties;
import com.rag.common.ApiResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * P16 流式调试观测接口 StreamDebugController
 * ----------------------------------------------------------------------------
 * 仅内部路由（/internal/**，由 InternalAuthFilter 校验 X-Internal-Token）：
 *   GET  /internal/stream-debug/status        记录器状态 + 旧路由拦截计数
 *   GET  /internal/stream-debug/list          按 sessionId 过滤的流摘要列表（倒序）
 *   GET  /internal/stream-debug/detail/{traceId} 单条流的完整事件序列/节流间隔/审计终态
 *   POST /internal/stream-debug/clear         清空内存记录
 *
 * 安全：ai.agent.stream.debug.enabled=false 时全部返回 403（门禁③），
 * 生产可一键关闭；不落库、不对外暴露，重启即清空。
 * ============================================================================
 */
@RestController("streamDebugController")
@RequestMapping("/internal/stream-debug")
public class StreamDebugController {

    private final StreamDebugRecorder recorder;

    private final StreamRouteProperties properties;

    private final ObjectProvider<StreamLegacyRouteFilter> legacyFilter;

    public StreamDebugController(StreamDebugRecorder recorder, StreamRouteProperties properties,
                                 ObjectProvider<StreamLegacyRouteFilter> legacyFilter) {
        this.recorder = recorder;
        this.properties = properties;
        this.legacyFilter = legacyFilter;
    }

    /**
     * 面板/记录器状态。
     *
     * @return 状态
     */
    @GetMapping("/status")
    public ResponseEntity<ApiResponse<Map<String, Object>>> status() {
        if (!properties.debugEnabled()) {
            return disabled();
        }
        Map<String, Object> data = new LinkedHashMap<>(recorder.status());
        StreamLegacyRouteFilter filter = legacyFilter.getIfAvailable();
        data.put("legacyRejected", filter == null ? 0L : filter.rejectedCount());
        data.put("legacyPath", StreamLegacyRouteFilter.LEGACY_PATH);
        data.put("newPath", "/internal/agent/stream/chat");
        data.put("debugPath", "/internal/stream-debug");
        return ResponseEntity.ok(ApiResponse.ok(data));
    }

    /**
     * 流摘要列表。
     *
     * @param sessionId 会话过滤（可空）
     * @param limit     条数（0=配置默认）
     * @return 列表
     */
    @GetMapping("/list")
    public ResponseEntity<ApiResponse<Map<String, Object>>> list(
            @RequestParam(value = "sessionId", required = false) Long sessionId,
            @RequestParam(value = "limit", required = false, defaultValue = "0") int limit) {
        if (!properties.debugEnabled()) {
            return disabled();
        }
        List<Map<String, Object>> traces = recorder.list(sessionId, limit);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("traces", traces);
        data.put("total", traces.size());
        data.put("sessionId", sessionId);
        data.put("debugEnabled", true);
        return ResponseEntity.ok(ApiResponse.ok(data));
    }

    /**
     * 单条流详情。
     *
     * @param traceId 链路 ID
     * @return 详情（404=未记录）
     */
    @GetMapping("/detail/{traceId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> detail(@PathVariable("traceId") String traceId) {
        if (!properties.debugEnabled()) {
            return disabled();
        }
        Map<String, Object> detail = recorder.detail(traceId);
        if (detail == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(ApiResponse.fail(6401, "未找到该 traceId 的流记录（可能已淘汰或未经过新流式接口）: " + traceId));
        }
        return ResponseEntity.ok(ApiResponse.ok(detail));
    }

    /**
     * 清空内存记录。
     *
     * @return 清理条数
     */
    @PostMapping("/clear")
    public ResponseEntity<ApiResponse<Map<String, Object>>> clear() {
        if (!properties.debugEnabled()) {
            return disabled();
        }
        int cleared = recorder.clear();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("cleared", cleared);
        return ResponseEntity.ok(ApiResponse.ok(data));
    }

    private ResponseEntity<ApiResponse<Map<String, Object>>> disabled() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(ApiResponse.fail(6501, "流式调试面板已关闭（ai.agent.stream.debug.enabled=false）"));
    }
}
