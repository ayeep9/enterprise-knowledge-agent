package com.rag.gateway.approval;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 审批安全配置（P30，前缀 rag.approval）。
 *
 * <p>rbac-enabled   ：审批 RBAC 切面开关，false 时恢复旧行为（仅登录校验）；
 * audit-enabled   ：审批审计落库开关，false 时不写 approval_audit。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "rag.approval")
public class ApprovalProperties {

    /** RBAC 切面开关。 */
    private boolean rbacEnabled = true;

    /** 审批审计开关。 */
    private boolean auditEnabled = true;
}
