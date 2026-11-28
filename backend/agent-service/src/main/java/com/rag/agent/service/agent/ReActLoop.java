package com.rag.agent.service.agent;

import com.rag.common.config.AgentProperties;
import com.rag.common.entity.ChatMessageEntity;
import com.rag.common.llm.ModelGateway;
import com.rag.common.llm.Usage;
import com.rag.common.session.SessionService;
import com.rag.rag.tool.Tool;
import com.rag.rag.tool.ToolRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ============================================================================
 * 自研 ReAct 循环 ReActLoop（P2 核心，禁止任何 AI 编排框架）
 * ----------------------------------------------------------------------------
 * 状态机驱动：
 *   IDLE → RUNNING（LLM 决策）→ TOOL_WAIT（工具执行）→ RUNNING（结果回灌）
 *     → ... → COMPLETED / FAILED；每步状态落 Redis（AgentContextService）。
 *
 * 循环伪代码：
 *   1. system 提示（可用工具清单）+ 会话历史 → 消息序列
 *   2. 意图预路由：天气关键词 → WEATHER（不改写）；否则按 RAG 意图走 QueryAnalyzer 改写
 *   3. for step in 1..maxSteps:
 *        模型决策（ToolRouter：原生 tools / prompt_json）
 *        有 tool_calls → 逐个执行工具（异常捕获为错误文本）→ 回灌 tool 消息 → 继续
 *        无 tool_calls → 模型正文即最终答案 → COMPLETED
 *   4. 超过 maxSteps 强制收尾（防死循环）
 *
 * 演示代码（Demo）：异常工具结果直接转文本回灌；
 * 生产推荐写法（Prod）：工具执行加超时/熔断、高风险工具转 WAITING_APPROVAL、
 *   每步写 tool_records 表（契约 §6）。
 */
@Slf4j
@Component
public class ReActLoop {

    /** 工具路由（function calling 策略） */
    private final ToolRouter toolRouter;

    /** 工具注册表 */
    private final ToolRegistry toolRegistry;

    /** 查询改写器 */
    private final QueryAnalyzer queryAnalyzer;

    /** 消息截断器 */
    private final MessageTruncator truncator;

    /** 状态机 */
    private final AgentStateMachine stateMachine;

    /** 上下文持久化 */
    private final AgentContextService contextService;

    /** 会话服务（读历史） */
    private final SessionService sessionService;

    /** Agent 参数 */
    private final AgentProperties props;

    /**
     * Spring 构造注入。
     */
    public ReActLoop(ToolRouter toolRouter,
                     ToolRegistry toolRegistry,
                     QueryAnalyzer queryAnalyzer,
                     MessageTruncator truncator,
                     AgentStateMachine stateMachine,
                     AgentContextService contextService,
                     SessionService sessionService,
                     AgentProperties props) {
        this.toolRouter = toolRouter;
        this.toolRegistry = toolRegistry;
        this.queryAnalyzer = queryAnalyzer;
        this.truncator = truncator;
        this.stateMachine = stateMachine;
        this.contextService = contextService;
        this.sessionService = sessionService;
        this.props = props;
    }

    /**
     * 跑一轮 ReAct 问答。
     *
     * @param taskId        任务 ID（= traceId）
     * @param sessionId     会话 ID
     * @param userId        用户 ID
     * @param query         用户原始问题
     * @param visibleDocIds 当前用户可见 doc_id 集合（工具权限范围快照）
     * @return 循环结果（最终答案 + 完整步骤轨迹 + token 用量）
     */
    public ReActResult run(String taskId, Long sessionId, String userId,
                           String query, Set<Long> visibleDocIds) {
        List<ReActStep> steps = new ArrayList<>();
        AgentContext ctx = new AgentContext();
        ctx.setTaskId(taskId);
        ctx.setSessionId(sessionId);
        ctx.setUserId(userId);
        ctx.setOriginalQuery(query);
        ctx.setMaxSteps(props.getMaxSteps());
        ctx.setVisibleDocIds(new ArrayList<>(visibleDocIds));
        contextService.save(ctx);

        List<Usage> usages = new ArrayList<>();
        try {
            stateMachine.transition(ctx, AgentState.RUNNING);
            contextService.save(ctx);

            // 1) 意图预路由 + 查询改写
            boolean weatherIntent = isWeatherQuery(query);
            String effectiveQuery = query;
            if (weatherIntent) {
                ctx.setIntent("WEATHER");
                steps.add(new ReActStep("DECISION", Map.of("intent", "WEATHER",
                        "reason", "问题包含天气/气温类关键词，路由天气工具")));
            } else {
                ctx.setIntent("RAG");
                List<ChatMessageEntity> history =
                        sessionService.recentHistory(sessionId, props.getSessionRecentWindow());
                String rewritten = queryAnalyzer.rewrite(query, history);
                effectiveQuery = rewritten;
                ctx.setRewrittenQuery(rewritten);
                steps.add(new ReActStep("QUERY_REWRITE", Map.of("original", query, "rewritten", rewritten)));
            }

            // 2) 组装消息序列：system（工具清单）+ 历史 + 当前问题
            List<ModelGateway.RichMessage> messages = new ArrayList<>();
            messages.add(ModelGateway.RichMessage.of("system", buildSystemPrompt()));
            List<ChatMessageEntity> history =
                    sessionService.recentHistory(sessionId, props.getSessionRecentWindow());
            for (ChatMessageEntity m : history) {
                if ("user".equals(m.getRole()) && query.equals(m.getContent())) {
                    continue; // 去掉刚落库的当前问题（下面单独追加改写后版本）
                }
                messages.add(ModelGateway.RichMessage.of(m.getRole(), m.getContent()));
            }
            messages.add(ModelGateway.RichMessage.of("user", effectiveQuery));

            // 3) ReAct 循环
            List<Map<String, Object>> toolSchemas = toolRegistry.definitions();
            String finalAnswer = null;
            for (int step = 1; step <= props.getMaxSteps(); step++) {
                ctx.incStep(1);
                // 仅在「非 RUNNING」时才迁入 RUNNING：首轮状态已是 RUNNING（上方 IDLE→RUNNING），
                // 重复迁移 RUNNING→RUNNING 会被状态机拒绝；TOOL_WAIT→RUNNING 的续跑场景才需要迁移。
                if (ctx.getState() != AgentState.RUNNING) {
                    stateMachine.transition(ctx, AgentState.RUNNING);
                }
                contextService.save(ctx);

                // 预算裁剪后再调模型
                List<ModelGateway.RichMessage> fitted = truncator.fit(messages);
                ModelGateway.ToolChatResult decision = toolRouter.route(fitted, toolSchemas);
                usages.add(decision.usage());

                if (decision.toolCalls() != null && !decision.toolCalls().isEmpty()) {
                    // 模型决定调用工具 → TOOL_WAIT
                    stateMachine.transition(ctx, AgentState.TOOL_WAIT);
                    // assistant 消息回写（携带 tool_calls）
                    messages.add(new ModelGateway.RichMessage("assistant", decision.answer(),
                            null, null, decision.toolCalls()));

                    for (ModelGateway.ToolCall tc : decision.toolCalls()) {
                        Tool tool = toolRegistry.get(tc.name()).orElse(null);
                        steps.add(new ReActStep("DECISION", Map.of(
                                "intent", intentOfTool(tc.name()),
                                "reason", "模型选择工具 " + tc.name())));
                        Map<String, Object> input = new LinkedHashMap<>(tc.args());
                        steps.add(new ReActStep("TOOL_CALL", Map.of(
                                "tool", tc.name(), "input", input)));

                        String output;
                        long toolStart = System.nanoTime();
                        if (tool == null) {
                            output = "未知工具：" + tc.name();
                        } else {
                            try {
                                // 注入隐藏权限上下文（模型不可见 __ 前缀键）
                                Map<String, Object> execArgs = new LinkedHashMap<>(tc.args());
                                execArgs.put("__visibleDocIds", new ArrayList<>(visibleDocIds));
                                execArgs.put("__userId", userId);
                                output = tool.execute(execArgs);
                            } catch (Exception e) {
                                // 演示代码：工具异常捕获为文本，Agent 可自解释
                                log.warn("[ReActLoop] 工具 {} 执行异常: {}", tc.name(), e.getMessage());
                                output = "工具执行异常：" + e.getMessage();
                            }
                        }
                        long toolCostMs = (System.nanoTime() - toolStart) / 1_000_000L;
                        output = truncator.truncateToolOutput(output);
                        // P30：TOOL_RESULT 携带真实耗时，SSE tool_detail 帧直接复用
                        Map<String, Object> resultDetail = new LinkedHashMap<>();
                        resultDetail.put("tool", tc.name());
                        resultDetail.put("outputSummary", output.length() > 200 ? output.substring(0, 200) + "…" : output);
                        resultDetail.put("latencyMs", toolCostMs);
                        steps.add(new ReActStep("TOOL_RESULT", resultDetail));
                        // tool 结果回灌
                        messages.add(new ModelGateway.RichMessage("tool", output,
                                tc.id(), tc.name(), null));
                    }
                    contextService.save(ctx);
                    // 结果回灌后进入下一轮 RUNNING
                    continue;
                }

                // 无工具调用 → 模型正文即最终答案
                finalAnswer = decision.answer() == null ? "" : decision.answer().trim();
                if (ctx.getIntent().equals("RAG")) {
                    ctx.setIntent("CHITCHAT");
                }
                steps.add(new ReActStep("ANSWER", Map.of("mode", "agent")));
                stateMachine.transition(ctx, AgentState.COMPLETED);
                contextService.save(ctx);
                return new ReActResult(finalAnswer, steps, mergeUsage(usages));
            }

            // 步数耗尽兜底（防死循环）
            String fallback = "已达最大推理步数 " + props.getMaxSteps() + "，未能得出结论，请换个更具体的问法。";
            steps.add(new ReActStep("ANSWER", Map.of("mode", "agent", "note", "maxSteps-exhausted")));
            stateMachine.transition(ctx, AgentState.COMPLETED);
            contextService.save(ctx);
            return new ReActResult(fallback, steps, mergeUsage(usages));
        } catch (Exception e) {
            log.error("[ReActLoop] 循环异常 taskId={}", taskId, e);
            ctx.setLastError(e.getMessage());
            try {
                stateMachine.transition(ctx, AgentState.FAILED);
            } catch (Exception ignored) {
                // 状态已终态也不掩盖原始异常
            }
            contextService.save(ctx);
            return new ReActResult("Agent 推理失败：" + e.getMessage(), steps, mergeUsage(usages));
        }
    }

    /**
     * 意图标签（DECISION 事件用，对齐契约 §6：RAG/WEATHER/CHITCHAT/HIGH_RISK）。
     *
     * @param toolName 工具名
     * @return 意图标签
     */
    private String intentOfTool(String toolName) {
        if ("weather_forecast".equals(toolName)) {
            return "WEATHER";
        }
        if ("knowledge_retrieval".equals(toolName)) {
            return "RAG";
        }
        return "HIGH_RISK";
    }

    /**
     * 天气意图关键词预路由（确定性演示规则）。
     *
     * @param query 用户问题
     * @return true=天气类问题
     */
    private boolean isWeatherQuery(String query) {
        if (query == null) {
            return false;
        }
        for (String kw : new String[]{"天气", "气温", "下雨", "降水", "weather", "温度多少度", "冷不冷", "热不热"}) {
            if (query.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 构造 system 提示（工具清单 + 行为约束）。
     *
     * @return system 文本
     */
    private String buildSystemPrompt() {
        StringBuilder sb = new StringBuilder();
        sb.append("你是企业私有知识库 Agent。你有两个可用工具：\n");
        for (Tool t : toolRegistry.all()) {
            sb.append("- ").append(t.name()).append("：").append(t.description()).append('\n');
        }
        sb.append("规则：\n")
          .append("1. 涉及公司制度/产品/运维/请假等内部问题，调用 knowledge_retrieval；\n")
          .append("2. 用户问天气/气温/降雨时，调用 weather_forecast；\n")
          .append("3. 纯闲聊（问候、致谢）直接用中文回答，不要调用工具；\n")
          .append("4. 拿到工具结果后，基于结果用简洁中文作答，不要编造结果之外的信息。");
        return sb.toString();
    }

    /**
     * 合并多轮 token 用量。
     *
     * @param usages 各轮用量
     * @return 合计
     */
    private Usage mergeUsage(List<Usage> usages) {
        int p = 0;
        int c = 0;
        int t = 0;
        for (Usage u : usages) {
            p += u.promptTokens();
            c += u.completionTokens();
            t += u.totalTokens();
        }
        return Usage.of(p, c, t);
    }

    /**
     * ReAct 循环结果（与 ChatResponse 契约对齐的步骤轨迹）。
     *
     * @param reply  最终答案
     * @param steps  步骤轨迹（QUERY_REWRITE/DECISION/TOOL_CALL/TOOL_RESULT/ANSWER）
     * @param usage  token 用量合计
     */
    public record ReActResult(String reply, List<ReActStep> steps, Usage usage) {
    }

    /**
     * 单步记录。
     *
     * @param type   步骤类型
     * @param detail 详情
     */
    public record ReActStep(String type, Map<String, Object> detail) {
    }
}
