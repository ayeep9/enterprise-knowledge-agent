package com.rag.gateway.ops;

import com.rag.common.ApiResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * P32 部署运维接口 OpsController
 * ----------------------------------------------------------------------------
 * GET  /api/ops/deploy/status  启动自检 + 停机状态（只读，供容器看门狗/运维）
 * POST /api/ops/deploy/drain   主动触发优雅停机（X-Internal-Token 校验）
 *
 * drain 用于开发环境模拟 SIGTERM：Windows 无原生 SIGTERM，容器内 docker stop
 * 仍走 JVM shutdown hook，两条路径最终都调用 GracefulShutdownManager。
 * ============================================================================
 */
@RestController
@RequestMapping("/api/ops/deploy")
public class OpsController {

    private final StartupPreCheckService preCheck;
    private final GracefulShutdownManager shutdownManager;
    private final String internalToken;

    public OpsController(StartupPreCheckService preCheck, GracefulShutdownManager shutdownManager,
                         @Value("${rag.internal.token:rag-internal-2026}") String internalToken) {
        this.preCheck = preCheck;
        this.shutdownManager = shutdownManager;
        this.internalToken = internalToken;
    }

    /**
     * 部署运行态。
     *
     * @return {startup, shutdown, time}
     */
    @GetMapping("/status")
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(
            @RequestHeader(value = "X-Internal-Token", required = false) String token) {
        if (token == null || !internalToken.equals(token)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.fail(1003, "内部令牌校验失败"));
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("startup", preCheck.status());
        data.put("shutdown", shutdownManager.status());
        data.put("time", System.currentTimeMillis());
        return ResponseEntity.ok(ApiResponse.ok(data));
    }

    /**
     * 触发优雅停机（异步执行，先返回 202）。
     *
     * @param token 内部令牌
     * @return 202 / 403 / 409
     */
    @PostMapping("/drain")
    public ResponseEntity<ApiResponse<Map<String, Object>>> drain(
            @RequestHeader(value = "X-Internal-Token", required = false) String token) {
        if (token == null || !internalToken.equals(token)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.fail(1003, "内部令牌校验失败"));
        }
        boolean accepted = shutdownManager.triggerAsync("ops-api");
        Map<String, Object> data = shutdownManager.status();
        if (!accepted) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.ok(data));
        }
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.ok(data));
    }
}
