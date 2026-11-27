package com.rag.common;

import lombok.Getter;

/**
 * ============================================================================
 * 错误码枚举 ErrorCode（契约 §6：code=0 成功，非 0 失败）
 * ----------------------------------------------------------------------------
 * 职责：
 *   集中定义业务错误码区间，便于前端按码分支处理。
 *   区间约定：1xxx=参数/鉴权，2xxx=文档，3xxx=会话/问答，5xxx=外部依赖。
 */
@Getter
public enum ErrorCode {

    // ---- 1xxx 参数与鉴权 ----
    /** 请求参数不合法 */
    BAD_REQUEST(1001, "请求参数不合法"),
    /** 未携带/无法识别用户（受保护接口既无 X-Auth-Token 也无 deprecated X-User-Id） */
    UNAUTHORIZED(1002, "未登录或用户身份缺失"),
    /** 无权限访问目标资源 */
    FORBIDDEN(1003, "无权限访问该资源"),
    /** 认证令牌无效（X-Auth-Token 格式无法解析/无法识别；演示版 Redis 未命中统一按过期处理） */
    TOKEN_INVALID(1004, "认证令牌无效"),
    /** 认证令牌已过期或不存在（Redis key auth:token:{token} 未命中，24h TTL 到期被清除） */
    TOKEN_EXPIRED(1005, "认证令牌已过期或不存在"),
    /**
     * R2 阶段B-B1：用户在 users 表存在但未设置密码哈希（password_hash IS NULL），
     * 即「请先设置密码」——不允许空密码直接登录。
     */
    PASSWORD_NOT_SET(1006, "该账号尚未设置密码，请先设置密码"),
    /**
     * R2 阶段B-B1：用户名或密码错误的统一业务码。
     * 注意「不泄露账号是否存在」：用户不存在 与 密码错误 返回**同一个 code/message**，
     * 避免攻击者据此枚举有效账号。
     */
    AUTH_FAILED(1007, "用户名或密码错误"),
    /**
     * R2 阶段B-B2：token 与登录时绑定的设备指纹（X-Device-Fingerprint）不一致；
     * 或 rag.auth.ip-strict=true 严格模式下登录 IP 发生变化。默认 IP 漂移仅告警不拦截。
     */
    TOKEN_DEVICE_MISMATCH(1008, "登录环境与签发时不一致（设备/IP 不匹配），请重新登录"),

    /** P30：跨租户访问被拦截。 */
    TENANT_FORBIDDEN(1009, "无权访问其他租户的数据"),

    /** P30：租户配额超限。 */
    TENANT_QUOTA_EXCEEDED(1010, "租户配额已超限"),

    /** P30：租户被停用。 */
    TENANT_DISABLED(1011, "租户已停用"),

    /** P31：低优先级请求在饱和时被拒绝（高优先级优先占用线程）。 */
    SLO_PRIORITY_REJECTED(1012, "当前请求繁忙，低优先级请求已排队/拒绝，请稍后重试"),

    /** P31：租户 QPS 超过 SLO 上限。 */
    SLO_QPS_EXCEEDED(1013, "租户请求速率超过 SLO 上限"),

    /** P31：热点 Key 触发旁路限流且无可复用缓存。 */
    SLO_HOTKEY_REJECTED(1014, "热点请求已触发限流旁路，请稍后重试"),

    /** P31：请求在 SLO 隔离池内等待超时。 */
    SLO_TIMEOUT(1015, "请求在 SLO 隔离池内等待超时"),

    /** P31：慢查询回放被拒绝（非平台管理员/高危请求）。 */
    SLO_REPLAY_BLOCKED(1016, "慢查询回放被拒绝"),

    // ---- 2xxx 文档 ----
    /** 文档不存在 */
    DOC_NOT_FOUND(2001, "文档不存在"),
    /** 文档解析失败 */
    DOC_PARSE_FAILED(2002, "文档解析失败"),
    /** 文档上传失败（对象存储/写库异常） */
    DOC_UPLOAD_FAILED(2003, "文档上传失败"),
    /** 上传扩展名不在白名单（rag.upload.allowed-extensions） */
    FILE_TYPE_NOT_ALLOWED(2004, "不支持的文件类型"),
    /** 文件实际内容（MIME 嗅探）与扩展名声明不符（伪装扩展名） */
    FILE_TYPE_MISMATCH(2005, "文件内容与扩展名不符"),
    /** 文件超过大小上限（50MB） */
    FILE_TOO_LARGE(2006, "文件超过大小限制(50MB)"),
    /** 空文件 */
    FILE_EMPTY(2007, "文件内容为空"),
    /**
     * A1（审查报告 R2 观察#3）：软删除外部资源清理失败（Milvus/BM25 清理异常）。
     * 此前复用 DOC_UPLOAD_FAILED(2003)，语义混淆；现独立成码，前端/运维可按码定位
     * 「删除链路」而非「上传链路」。outbox 已置 FAILED 待补偿（A2 定时重扫）。
     */
    DOC_SOFT_DELETE_FAILED(2008, "文档软删除(回收站)清理失败，请稍后重试或联系管理员"),
    /**
     * A1：回收站恢复失败（从 MinIO 回读原文件→重嵌→重插 Milvus/重建 BM25 任一步异常）。
     * outbox RESTORE 已置 FAILED 待补偿。
     */
    DOC_RESTORE_FAILED(2009, "文档恢复失败，请稍后重试或联系管理员"),
    /**
     * A1：彻底删除失败（MinIO 对象/权限行/元数据行清理异常）。
     * outbox PURGE 已置 FAILED 待补偿；该文档仍在回收站/库中，可重试 purge。
     */
    DOC_PURGE_FAILED(2010, "文档彻底删除失败，请稍后重试或联系管理员"),
    /** P19：知识库空间配额超限（文档数/分片数/存储容量任一超限，写入入口直接拦截）。 */
    SPACE_QUOTA_EXCEEDED(2011, "知识库空间配额已超限"),
    /** P19：知识库空间已停用（Nacos 白名单或生命周期停用，写操作拦截）。 */
    SPACE_DISABLED(2012, "知识库空间已停用"),
    /** P19：知识库空间不存在。 */
    SPACE_NOT_FOUND(2013, "知识库空间不存在"),
    /** P19：空间成员/角色非法（角色非法、重复成员、移除所有者等）。 */
    SPACE_MEMBER_INVALID(2014, "空间成员或角色配置非法"),
    /** P19：空间删除被拒绝（空间内仍有未删除文档）。 */
    SPACE_DELETE_BLOCKED(2015, "知识库空间内仍有未删除文档，禁止删除"),
    /** P23：评估任务不存在或不属于当前可见范围。 */
    EVAL_TASK_NOT_FOUND(2016, "评估任务不存在"),
    /** P23：标注工单非法（样本未派单、工单已提交、受派人非法）。 */
    EVAL_TICKET_INVALID(2017, "标注工单非法"),
    /** P23：打分非法（维度越界/缺少工单/坏样本类型非法）。 */
    EVAL_SCORE_INVALID(2018, "标注打分非法"),
    /** P24：反馈参数非法（缺少 kbId/类型非法/会话 ID 非法）。 */
    FEEDBACK_INVALID(2019, "反馈参数非法"),
    /** P24：反馈功能已关闭（总开关 enabled=false）。 */
    FEEDBACK_DISABLED(2020, "反馈功能已关闭"),
    /** P25：告警工单不存在或不在可见范围。 */
    ALARM_TICKET_NOT_FOUND(2021, "告警工单不存在"),
    /** P25：告警工单当前状态不允许该操作（如重复处理已 RESOLVED）。 */
    ALARM_TICKET_STATE_INVALID(2022, "告警工单当前状态不允许该操作"),
    /** P25：诊断引擎已关闭（rag.diagnose.enabled=false）。 */
    DIAGNOSE_DISABLED(2023, "诊断引擎已关闭"),

    // ---- 3xxx 会话与问答 ----
    /** 会话不存在或不属于当前用户 */
    SESSION_NOT_FOUND(3001, "会话不存在"),
    /** 问答流水线失败（检索/LLM 异常） */
    CHAT_FAILED(3002, "问答服务异常"),
    /** 审批单状态已变更（并发审批 CAS 冲突：另一请求已抢先把 PENDING 置为终态） */
    APPROVAL_STATE_CHANGED(3003, "审批单状态已变更，可能是并发审批或重复操作"),
    /** P2 项7：审批通过后异步执行时，Redis 中该任务上下文已丢失（ctx=null）——拒绝执行高危工具，要求重新发起任务 */
    APPROVAL_CONTEXT_LOST(3004, "任务上下文已过期，请重新发起任务"),

    // ---- 5xxx 外部依赖 ----
    /** 向量库不可用 */
    MILVUS_UNAVAILABLE(5001, "向量库 Milvus 不可用"),
    /** 对象存储不可用 */
    MINIO_UNAVAILABLE(5002, "对象存储 MinIO 不可用"),
    /** Embedding 服务不可用 */
    EMBEDDING_UNAVAILABLE(5003, "Embedding 服务不可用"),
    /** LLM 服务不可用 */
    LLM_UNAVAILABLE(5004, "大模型服务不可用"),

    // ---- 4xxx 客户端资源 ----
    /** 请求的资源/路由不存在（P29/D9：未知路径统一 404，不再落入 500） */
    RESOURCE_NOT_FOUND(4040, "资源不存在"),

    // ---- 9xxx 兜底 ----
    /** 服务器内部错误 */
    INTERNAL_ERROR(9999, "服务器内部错误");

    /** 业务码值 */
    private final int code;

    /** 默认提示语 */
    private final String message;

    /**
     * 枚举构造。
     *
     * @param code    业务码
     * @param message 默认提示语
     */
    ErrorCode(int code, String message) {
        this.code = code;
        this.message = message;
    }
}
