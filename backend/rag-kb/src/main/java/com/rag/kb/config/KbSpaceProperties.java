package com.rag.kb.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 * 知识库空间配置 KbSpaceProperties（P19，前缀 ai.kb.space）
 * ----------------------------------------------------------------------------
 * 全部键支持 Nacos 下发并热刷新（ConfigurationPropertiesRebinder 就地重绑）：
 *   总开关 / RBAC 开关 / 配额开关 / 审计开关 / 全局默认配额 /
 *   超限是否排队放行 / 停用空间是否放行检索 / 平台管理员旁路 / 停用白名单 / 分页上限。
 * 关闭 rbac-enabled 时退化为 P18 的单 owner 鉴权（owner 或平台 ADMIN）。
 * ============================================================================
 */
@Data
@ConfigurationProperties(prefix = "ai.kb.space")
public class KbSpaceProperties {

    /** 空间模块总开关（false=空间 CRUD/成员/配额接口 503，导入仍走旧鉴权）。 */
    private boolean enabled = true;

    /** RBAC 开关（false=回退单 owner 鉴权，成员表忽略）。 */
    private boolean rbacEnabled = true;

    /** 配额开关（false=不做配额校验，接口仍可查用量）。 */
    private boolean quotaEnabled = true;

    /** 空间审计开关（false=不写 kb-space 审计事件）。 */
    private boolean auditEnabled = true;

    /** 默认文档数上限（空间未配置配额时生效，0=不限）。 */
    private int defaultMaxDocuments = 1000;

    /** 默认分片数上限。 */
    private int defaultMaxChunks = 100000;

    /** 默认 MinIO 存储上限（字节，默认 1 GiB）。 */
    private long defaultMaxStorageBytes = 1073741824L;

    /** 超限是否排队放行（true=超限仍接受上传，由 MQ 串行消费；false=直接拦截）。 */
    private boolean allowQueueWhenExceeded = false;

    /** 停用空间是否放行只读检索（true=检索可用，写操作始终拦截）。 */
    private boolean readAllowedWhenDisabled = true;

    /** 平台管理员（users.role=ADMIN）是否按空间 ADMIN 旁路（不等同 OWNER）。 */
    private boolean allowPlatformAdmin = true;

    /** Nacos 停用空间白名单（spaceId 列表，命中即停用，读写按 readAllowedWhenDisabled 处理）。 */
    private List<String> disabledSpaces = new ArrayList<>();

    /** 成员/空间列表单页上限。 */
    private int maxPageSize = 100;

    /**
     * 空间是否被 Nacos 白名单停用。
     *
     * @param kbId 空间 ID
     * @return true=停用
     */
    public boolean disabledByConfig(String kbId) {
        if (kbId == null || disabledSpaces == null || disabledSpaces.isEmpty()) {
            return false;
        }
        for (String s : disabledSpaces) {
            if (s != null && s.trim().equalsIgnoreCase(kbId.trim())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 生效分页上限（1~500）。
     *
     * @return 上限
     */
    public int effectiveMaxPageSize() {
        return Math.max(1, Math.min(500, maxPageSize));
    }

    /**
     * 生效默认文档上限（负数归零=不限）。
     *
     * @return 上限
     */
    public int effectiveDefaultMaxDocuments() {
        return Math.max(0, defaultMaxDocuments);
    }

    /**
     * 生效默认分片上限（负数归零=不限）。
     *
     * @return 上限
     */
    public int effectiveDefaultMaxChunks() {
        return Math.max(0, defaultMaxChunks);
    }

    /**
     * 生效默认存储上限（负数归零=不限）。
     *
     * @return 上限（字节）
     */
    public long effectiveDefaultMaxStorageBytes() {
        return Math.max(0L, defaultMaxStorageBytes);
    }
}
