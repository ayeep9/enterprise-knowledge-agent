package com.rag.agent.service.agent;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 * Agent 上下文 AgentContext（契约 §6 Redis key：agent:ctx:{taskId}）
 * ----------------------------------------------------------------------------
 * 职责：
 *   承载一次 Agent 任务的全部运行时状态，持久化到 Redis，
 *   支持步骤中断后恢复、步骤回溯（演示规模：单任务单次问答）。
 *
 * 演示代码（Demo）：全量 JSON 落 Redis（24h TTL），无快照压缩；
 * 生产推荐写法（Prod）：状态机事件流（event sourcing）追加写而非整对象覆盖，
 *   支持任务级断点续跑与审计回溯。
 */
@Data
public class AgentContext {

    /** 任务 ID（traceId 复用，Redis key = agent:ctx:{taskId}） */
    private String taskId;

    /** 会话 ID */
    private Long sessionId;

    /** 用户 ID */
    private String userId;

    /** 当前状态 */
    private AgentState state = AgentState.IDLE;

    /** 原始用户问题 */
    private String originalQuery;

    /** QueryAnalyzer 改写后查询（RAG 意图生效） */
    private String rewrittenQuery;

    /** 意图标签：RAG / WEATHER / CHITCHAT / HIGH_RISK */
    private String intent;

    /** 已执行的 ReAct 步数 */
    private int stepCount;

    /** 最大步数（防死循环） */
    private int maxSteps = 8;

    /** 当前用户可见 doc_id（权限范围快照，注入工具调用） */
    private List<Long> visibleDocIds = new ArrayList<>();

    /** 最近错误信息 */
    private String lastError;

    /**
     * 记录一步状态推进。
     *
     * @param steps 推进步数
     */
    public void incStep(int steps) {
        this.stepCount += steps;
    }
}
