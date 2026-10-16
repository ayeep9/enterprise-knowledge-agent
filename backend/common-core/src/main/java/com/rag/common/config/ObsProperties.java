package com.rag.common.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ============================================================================
 * 可观测参数 ObsProperties（rag.obs.*，P3）
 * ----------------------------------------------------------------------------
 * 控制 TraceFilter / MetricsService / BadCaseService 的开关与阈值：
 *   - enabled：总开关，关闭后不写 tool_records / bad_cases（调试用）；
 *   - badcaseZeroHit / badcaseToolError：坏例规则开关；
 *   - maxRecordChars：tool_records 的 input/output 截断长度，防 TEXT 打爆。
 */
@Data
@ConfigurationProperties(prefix = "rag.obs")
public class ObsProperties {

    /** 可观测总开关（演示默认开） */
    private boolean enabled = true;

    /** 检索零命中是否登记坏例 */
    private boolean badcaseZeroHit = true;

    /** 工具执行异常是否登记坏例 */
    private boolean badcaseToolError = true;

    /** tool_records 单行 input/output 最大字符数（TEXT 列安全截断） */
    private int maxRecordChars = 2000;
}
