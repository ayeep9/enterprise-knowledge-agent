package com.rag.agent.engine;

import com.rag.agent.service.agent.AgentContext;
import com.rag.common.entity.AgentSnapshotEntity;
import com.rag.common.entity.ApprovalEntity;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * ============================================================================
 * SpringAI 审批续跑钩子 SpringAiAgentResumeHook（P26 门禁④）
 * ----------------------------------------------------------------------------
 * 链路：
 *   approve → ApprovalExecutionService 在分布式锁内执行 delete_doc →
 *   成功后回调本钩子 → 读取 rag_agent_snapshot → ReactAgent 续跑 →
 *   快照置 RESUMED → 最终答案回写 approvals.final_answer 与 chat_messages。
 * 幂等：快照 CAS（PENDING_APPROVAL→RESUMED）失败即放弃（重复消费/重复审批安全）。
 */
@Slf4j
@Component
public class SpringAiAgentResumeHook implements AgentResumeHook {

    private final SpringAiAlibabaAgentEngine engine;
    private final AgentSnapshotService snapshotService;
    private final AgentEngineSettings settings;
    private final AgentEngineMetrics metrics;

    public SpringAiAgentResumeHook(SpringAiAlibabaAgentEngine engine,
                                   AgentSnapshotService snapshotService,
                                   AgentEngineSettings settings,
                                   AgentEngineMetrics metrics) {
        this.engine = engine;
        this.snapshotService = snapshotService;
        this.settings = settings;
        this.metrics = metrics;
    }

    @Override
    public String engine() {
        return SpringAiAlibabaAgentEngine.ENGINE;
    }

    @Override
    public Optional<String> onApproved(ApprovalEntity approval, AgentContext ctx, String toolOutput) {
        if (!settings.springAiEnabled() || !engine.available()) {
            return Optional.empty();
        }
        AgentSnapshotEntity snapshot = snapshotService.find(approval.getTaskId()).orElse(null);
        if (snapshot == null) {
            log.info("[AgentResume] 无快照（自研链路或已清理），跳过 SpringAI 续跑 taskId={}",
                    approval.getTaskId());
            return Optional.empty();
        }
        if (!AgentSnapshotService.STATUS_PENDING.equals(snapshot.getStatus())) {
            log.info("[AgentResume] 快照状态={}，跳过续跑 taskId={}", snapshot.getStatus(), approval.getTaskId());
            return Optional.empty();
        }
        long start = System.currentTimeMillis();
        try {
            String prompt = "工具 " + approval.getAction() + " 已执行成功，输出：" + toolOutput;
            String answer = engine.resume(snapshot, ctx, prompt);
            if (answer == null || answer.isBlank()) {
                log.warn("[AgentResume] 续跑答案为空，保留审批执行话术 taskId={}", approval.getTaskId());
                return Optional.empty();
            }
            boolean marked = snapshotService.markResumed(approval.getTaskId(), answer);
            metrics.recordRun(SpringAiAlibabaAgentEngine.ENGINE + "-resume",
                    System.currentTimeMillis() - start, true);
            if (!marked) {
                log.info("[AgentResume] 快照已被其他线程恢复，放弃本次续跑 taskId={}", approval.getTaskId());
                return Optional.empty();
            }
            return Optional.of(answer);
        } catch (Exception e) {
            metrics.recordRun(SpringAiAlibabaAgentEngine.ENGINE + "-resume",
                    System.currentTimeMillis() - start, false);
            log.warn("[AgentResume] 续跑失败（保留工具执行话术）taskId={}: {}",
                    approval.getTaskId(), e.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public void onRejected(ApprovalEntity approval, AgentContext ctx) {
        try {
            snapshotService.markRejected(approval.getTaskId());
        } catch (Exception e) {
            log.warn("[AgentResume] 拒绝时更新快照失败 taskId={}: {}", approval.getTaskId(), e.getMessage());
        }
    }
}
