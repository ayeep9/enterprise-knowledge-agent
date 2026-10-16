package com.rag.agent.common;

import lombok.Data;

import java.io.Serializable;

/**
 * ============================================================================
 * 统一响应包装 ApiResponse&lt;T&gt;（契约 §6：{ code, message, data }）
 * ----------------------------------------------------------------------------
 * 职责：
 *   所有 REST 接口统一返回结构。code=0 表示成功，非 0 表示业务错误。
 *
 * 生产注意事项（Prod）：
 *   - 演示代码（Demo）：异常详情直接 message 返回；
 *   - 生产推荐写法：区分对外 message 与内部 traceId，错误码走字典表，
 *     对外不暴露堆栈/SQL 细节。
 * ============================================================================
 *
 * @param <T> data 载荷类型
 */
@Data
public class ApiResponse<T> implements Serializable {

    /** 业务码：0=成功，非 0=失败 */
    private int code;

    /** 提示信息 */
    private String message;

    /** 业务数据载荷 */
    private T data;

    /**
     * 成功响应（无 data）。
     *
     * @param <T> 载荷类型
     * @return code=0 的成功响应
     */
    public static <T> ApiResponse<T> ok() {
        return ok(null);
    }

    /**
     * 成功响应（带 data）。
     *
     * @param data 业务数据
     * @param <T>  载荷类型
     * @return code=0 的成功响应
     */
    public static <T> ApiResponse<T> ok(T data) {
        ApiResponse<T> resp = new ApiResponse<>();
        resp.setCode(0);
        resp.setMessage("ok");
        resp.setData(data);
        return resp;
    }

    /**
     * 失败响应（按错误码枚举）。
     *
     * @param errorCode 错误码枚举
     * @param <T>       载荷类型
     * @return code=错误码值 的失败响应
     */
    public static <T> ApiResponse<T> fail(ErrorCode errorCode) {
        return fail(errorCode.getCode(), errorCode.getMessage());
    }

    /**
     * 失败响应（自定义 message）。
     *
     * @param code    业务码
     * @param message 错误描述
     * @param <T>     载荷类型
     * @return 失败响应
     */
    public static <T> ApiResponse<T> fail(int code, String message) {
        ApiResponse<T> resp = new ApiResponse<>();
        resp.setCode(code);
        resp.setMessage(message);
        return resp;
    }
}
