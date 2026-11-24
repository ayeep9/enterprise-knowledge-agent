package com.rag.kb.diagnose.rule.impl;

import com.rag.kb.diagnose.config.DiagnoseProperties;
import com.rag.kb.diagnose.rule.DiagnosisContext;
import com.rag.kb.diagnose.rule.DiagnosisRule;
import com.rag.kb.diagnose.rule.RootCauseType;
import com.rag.kb.diagnose.rule.RuleFinding;

import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 * 工具调用异常规则 ToolCallRule（P25）
 * ----------------------------------------------------------------------------
 * 复用 P12 审计表 agent_tool_audit 的失败计数（窗口内 success=false），
 * 达到 tool-failure-count 时开一条「全局工单」（spaceId=__global__，仅平台管理员可见）。
 * 该规则不归属具体空间（审计表无空间维度），避免错误归因。
 * ============================================================================
 */
public class ToolCallRule implements DiagnosisRule {

    @Override
    public String name() {
        return "tool-call";
    }

    @Override
    public List<RuleFinding> evaluate(DiagnosisContext ctx) {
        List<RuleFinding> out = new ArrayList<>();
        DiagnoseProperties p = ctx.properties();
        if (ctx.toolFailureCount() >= p.getToolFailureCount()) {
            out.add(new RuleFinding("TOOL_CALL_ERROR", RootCauseType.UNKNOWN, RuleFinding.GLOBAL_SCOPE,
                    null, null, null, p.getToolFailureCount(), ctx.toolFailureCount(),
                    "窗口内工具调用失败 " + ctx.toolFailureCount() + " 次（阈值 "
                            + p.getToolFailureCount() + "），详见 /internal/tool-audit/list?success=false",
                    List.of(), ctx.traceId()));
        }
        return out;
    }
}
