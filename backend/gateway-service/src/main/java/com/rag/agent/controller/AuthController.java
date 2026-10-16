package com.rag.agent.controller;

import com.rag.agent.common.ApiResponse;
import com.rag.agent.common.BizException;
import com.rag.agent.common.ErrorCode;
import com.rag.agent.dto.request.ChangePasswordRequest;
import com.rag.agent.dto.request.LoginRequest;
import com.rag.agent.dto.response.LoginResult;
import com.rag.agent.entity.UserEntity;
import com.rag.agent.service.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ============================================================================
 * 认证控制器（P1 项1：/api/auth/*；R2 阶段B：密码必填 + 设备/IP 绑定 + 改密）
 * ----------------------------------------------------------------------------
 * 端点：
 *   POST /api/auth/login          登录（body {userId, password 必填}，可选头 X-Device-Fingerprint）
 *   POST /api/auth/change-password 改密（X-Auth-Token，body {oldPassword, newPassword}）
 *   POST /api/auth/logout          登出（X-Auth-Token 头），删 Redis token
 *   GET  /api/auth/me             当前登录用户信息（X-Auth-Token 头）
 *
 * 生产推荐写法（Prod）：登录加限流/验证码；换 JWT 后本控制器只留 /me。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    /** 认证服务 */
    private final AuthService authService;

    /**
     * Spring 构造注入。
     *
     * @param authService 认证服务
     */
    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    /**
     * 登录（R2-B1：password 必填 + BCrypt；R2-B2：可选采集设备指纹与客户端 IP 绑定 token）。
     *
     * @param req     {userId, password}
     * @param fp      请求头 X-Device-Fingerprint（可选；携带后该 token 强绑定设备）
     * @param request HTTP 请求（用于解析客户端 IP）
     * @return {token, userId, displayName}
     */
    @PostMapping("/login")
    public ApiResponse<LoginResult> login(@RequestBody LoginRequest req,
                                          @RequestHeader(value = "X-Device-Fingerprint", required = false) String fp,
                                          HttpServletRequest request) {
        if (req == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "请求体不能为空");
        }
        String clientIp = AuthService.clientIp(request);
        return ApiResponse.ok(authService.login(req.getUserId(), req.getPassword(), fp, clientIp));
    }

    /**
     * 修改密码（R2-B1 可选演示端点）：校验旧密码 → 写新哈希 → 旧 token 全部失效。
     *
     * @param token   X-Auth-Token
     * @param req     {oldPassword, newPassword}
     * @param fp      请求头 X-Device-Fingerprint（须与登录时一致）
     * @param request HTTP 请求
     * @return {changed: true}
     */
    @PostMapping("/change-password")
    public ApiResponse<Map<String, Object>> changePassword(
            @RequestHeader(value = "X-Auth-Token", required = false) String token,
            @RequestBody ChangePasswordRequest req,
            @RequestHeader(value = "X-Device-Fingerprint", required = false) String fp,
            HttpServletRequest request) {
        if (req == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "请求体不能为空");
        }
        authService.changePassword(token, req.getOldPassword(), req.getNewPassword(),
                fp, AuthService.clientIp(request));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("changed", true);
        return ApiResponse.ok(data);
    }

    /**
     * 登出（删除 Redis token；重复登出幂等）。
     *
     * @param token X-Auth-Token 头
     * @return {loggedOut: true}
     */
    @PostMapping("/logout")
    public ApiResponse<Map<String, Object>> logout(@RequestHeader(value = "X-Auth-Token", required = false) String token) {
        boolean deleted = authService.logout(token);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("loggedOut", deleted);
        return ApiResponse.ok(data);
    }

    /**
     * 当前登录用户信息。
     *
     * @param token   X-Auth-Token 头
     * @param fp      请求头 X-Device-Fingerprint
     * @param request HTTP 请求
     * @return {userId, displayName, role}
     */
    @GetMapping("/me")
    public ApiResponse<Map<String, Object>> me(@RequestHeader(value = "X-Auth-Token", required = false) String token,
                                                @RequestHeader(value = "X-Device-Fingerprint", required = false) String fp,
                                                HttpServletRequest request) {
        UserEntity user = authService.me(token, fp, AuthService.clientIp(request));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("userId", user.getUserId());
        data.put("displayName", user.getDisplayName());
        data.put("role", user.getRole());
        return ApiResponse.ok(data);
    }
}
