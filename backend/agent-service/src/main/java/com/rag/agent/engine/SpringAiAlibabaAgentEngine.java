package com.rag.agent.engine;

import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.rag.agent.service.agent.AgentContext;
import com.rag.agent.service.agent.AgentContextService;
import com.rag.agent.service.agent.AgentIntentPolicy;
import com.rag.agent.service.agent.AgentState;
import com.rag.agent.service.agent.AgentStateMachine;
import com.rag.agent.service.agent.MainAgent;
import com.rag.agent.service.agent.RagSubAgent;
import com.rag.agent.service.agent.ReActLoop;
import com.rag.agent.service.agent.SubAgentResult;
import com.rag.agent.service.agent.WeatherSubAgent;
import com.rag.common.config.AgentProperties;
import com.rag.common.entity.AgentSnapshotEntity;
import com.rag.common.llm.Usage;
import com.rag.common.obs.BadCaseService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * ============================================================================
 * SpringAI Alibaba 主引擎 SpringAiAlibabaAgentEngine（P26 默认主线）
 * ----------------------------------------------------------------------------
 * 编排：
 *   1. 意图路由复用 {@link AgentIntentPolicy}（与自研引擎完全一致）；
 *   2. RAG / 天气意图仍走存量子代理（检索、权限、负反馈、诊断埋点全部复用），
 *      子代理只回 ≤summaryMaxChars 的摘要进入主上下文（门禁⑤：隔离）；
 *   3. 主推理交给 SpringAI Alibaba {@link ReactAgent}（ReAct + 原生 function calling），
 *      工具经 {@link ToolAdapter} 从唯一的自研 ToolRegistry 适配而来（门禁③）；
 *   4. 高危删除类请求由 {@link AgentApprovalAspect} 在入口拦截挂起，
 *      本引擎永远看不到高危请求（门禁④）。
 *
 * 流式：优先 ReactAgent.streamMessages 逐消息回调（P5-C 逐 token 语义），
 *   消息可能是增量也可能是累积文本，统一用 acceptDelta 去重；为空则回退一次性 call()。
 */
@Slf4j
@Component
public class SpringAiAlibabaAgentEngine implements AgentEngine {

    /** 引擎标识（metrics 标签值） */
    public static final String ENGINE = AgentEngineSettings.MODE_SPRING_AI;

    /** 主代理 system 提示：只基于工具/子代理摘要作答，禁止编造 */
    private static final String SYSTEM_PROMPT =
            "你是企业知识库主代理（Spring AI Alibaba ReAct Agent）。你可以调用知识库检索、"
            + "日期计算、文档元信息等工具，但必须遵守：1) 只依据工具返回结果或输入中的资料摘要作答；"
            + "2) 资料未提及或工具无结果时，明确告诉用户暂未找到相关资料，不要编造；"
            + "3) 高危删除类操作不允许自行执行，必须等待人工审批；4) 用简洁中文直接回答。";

    private final SpringAiChatModelProvider chatModelProvider;
    private final ToolAdapter toolAdapter;
    private final RagSubAgent ragSub;
    private final WeatherSubAgent weatherSub;
    private final AgentStateMachine stateMachine;
    private final AgentContextService ctxService;
    private final BadCaseService badCase;
    private final AgentProperties props;
    private final SpringAiAgentProperties springAiProps;
    private final AgentEngineMetrics metrics;

    public SpringAiAlibabaAgentEngine(SpringAiChatModelProvider chatModelProvider,
                                      ToolAdapter toolAdapter,
                                      RagSubAgent ragSub,
                                      WeatherSubAgent weatherSub,
                                      AgentStateMachine stateMachine,
                                      AgentContextService ctxService,
                                      BadCaseService badCase,
                                      AgentProperties props,
                                      SpringAiAgentProperties springAiProps,
                                      AgentEngineMetrics metrics) {
        this.chatModelProvider = chatModelProvider;
        this.toolAdapter = toolAdapter;
        this.ragSub = ragSub;
        this.weatherSub = weatherSub;
        this.stateMachine = stateMachine;
        this.ctxService = ctxService;
        this.badCase = badCase;
        this.props = props;
        this.springAiProps = springAiProps;
        this.metrics = metrics;
    }

    @Override
    public String name() {
        return ENGINE;
    }

    @Override
    public boolean available() {
        return springAiProps.isEnabled() && chatModelProvider.get() != null;
    }

    @Override
    public MainAgent.MainAgentResult run(String traceId, Long sessionId, String userId,
                                         String query, Set<Long> visibleDocIds) {
        return run(traceId, sessionId, userId, query, visibleDocIds, null);
    }

    @Override
    public MainAgent.MainAgentResult run(String traceId, Long sessionId, String userId,
                                         String query, Set<Long> visibleDocIds,
                                         Consumer<String> onToken) {
        long start = System.currentTimeMillis();
        List<ReActLoop.ReActStep> steps = new ArrayList<>();
        List<Usage> usages = new ArrayList<>();

        AgentContext ctx = new AgentContext();
        ctx.setTaskId(traceId);
        ctx.setSessionId(sessionId);
        ctx.setUserId(userId);
        ctx.setOriginalQuery(query);
        ctx.setMaxSteps(props.getMaxSteps());
        ctx.setVisibleDocIds(visibleDocIds == null ? new ArrayList<>() : new ArrayList<>(visibleDocIds));
        stateMachine.transition(ctx, AgentState.RUNNING);
        ctxService.save(ctx);

        String intent = AgentIntentPolicy.detectIntent(query);
        ctx.setIntent(intent);
        steps.add(new ReActLoop.ReActStep("DECISION", new LinkedHashMap<>(Map.of(
                "intent", intent,
                "reason", AgentIntentPolicy.intentReason(intent),
                "engine", ENGINE))));

        try {
            // 高危请求由切面拦截；若因单元测试/直连调用漏过切面，抛出让门面回退自研引擎（自研链路自带 HITL）
            if ("HIGH_RISK".equals(intent)) {
                throw new IllegalStateException("HIGH_RISK 请求必须经 AgentApprovalAspect 挂起，不接受直接推理");
            }

            String summary = null;
            if ("WEATHER".equals(intent)) {
                SubAgentResult sr = weatherSub.run(query);
                usages.add(sr.usage());
                summary = truncate(sr.summary());
                steps.add(new ReActLoop.ReActStep("SUB_AGENT",
                        Map.of("subAgent", "WEATHER", "summary", summary)));
            } else if ("RAG".equals(intent)) {
                SubAgentResult sr = ragSub.run(query, visibleDocIds);
                usages.add(sr.usage());
                summary = truncate(sr.summary());
                if (sr.zeroHit()) {
                    badCase.recordZeroHit(query);
                }
                steps.add(new ReActLoop.ReActStep("SUB_AGENT",
                        Map.of("subAgent", "RAG", "summary", summary)));
            }

            ChatModel model = chatModelProvider.get();
            if (model == null) {
                throw new IllegalStateException("ChatModel 不可用（rag.llm / ai.bridge 未就绪）");
            }
            List<ToolCallback> tools = springAiProps.isToolsEnabled()
                    ? toolAdapter.toSpringAiCallbacks(userId, visibleDocIds) : List.of();
            ReactAgent agent = ReactAgent.builder()
                    .name("main-agent")
                    .description("企业私有知识库主代理（Spring AI Alibaba ReAct）")
                    .instruction(SYSTEM_PROMPT)
                    .model(model)
                    .tools(tools)
                    .build();

            String userInput = buildUserInput(query, summary);
            String answer = onToken != null
                    ? streamAnswer(agent, userInput, onToken)
                    : callAnswer(agent, userInput);
            if (answer == null || answer.isBlank()) {
                answer = summary != null && !summary.isBlank()
                        ? summary : "暂未找到相关资料，请补充文档或换个问法。";
                if (onToken != null && !answer.isEmpty()) {
                    onToken.accept(answer);
                }
            }

            steps.add(new ReActLoop.ReActStep("ANSWER", Map.of("mode", "spring-ai", "tools", tools.size())));
            stateMachine.transition(ctx, AgentState.COMPLETED);
            ctxService.save(ctx);
            ctxService.delete(traceId);
            long latency = System.currentTimeMillis() - start;
            metrics.recordRun(ENGINE, latency, true);
            log.info("[SpringAIEngine] 完成 intent={}, tools={}, latencyMs={}, stream={}",
                    intent, tools.size(), latency, onToken != null);
            return new MainAgent.MainAgentResult(answer, steps, mergeUsage(usages), null, latency);
        } catch (Exception e) {
            log.error("[SpringAIEngine] 编排异常 traceId={}", traceId, e);
            badCase.recordLlmError(query, e.getMessage());
            try {
                stateMachine.transition(ctx, AgentState.FAILED);
            } catch (Exception ignored) {
                // 已终态不掩盖原异常
            }
            ctxService.save(ctx);
            metrics.recordRun(ENGINE, System.currentTimeMillis() - start, false);
            throw new IllegalStateException("SpringAI 引擎执行失败：" + e.getMessage(), e);
        }
    }

    /**
     * 审批通过后续跑：用快照里的问题 + 工具执行结果重新推理，产出最终答案。
     *
     * @param snapshot 会话快照
     * @param ctx      Agent 上下文（提供用户/可见文档）
     * @param prompt   工具执行结果说明
     * @return 最终答案
     */
    public String resume(AgentSnapshotEntity snapshot, AgentContext ctx, String prompt) {
        ChatModel model = chatModelProvider.get();
        if (model == null) {
            throw new IllegalStateException("ChatModel 不可用，无法续跑");
        }
        Set<Long> visible = ctx == null || ctx.getVisibleDocIds() == null
                ? Set.of() : Set.copyOf(ctx.getVisibleDocIds());
        String userId = ctx == null ? null : ctx.getUserId();
        ReactAgent agent = ReactAgent.builder()
                .name("main-agent")
                .description("企业私有知识库主代理（审批恢复续跑）")
                .instruction(SYSTEM_PROMPT)
                .model(model)
                .tools(toolAdapter.toSpringAiCallbacks(userId, visible))
                .build();
        List<Message> messages = new ArrayList<>();
        messages.add(new UserMessage(snapshot.getQueryText() == null ? "" : snapshot.getQueryText()));
        messages.add(new UserMessage("【人工审批已通过】" + prompt
                + "\n请基于上述执行结果，继续回答用户最初的问题，不要编造未执行的操作。"));
        try {
            AssistantMessage answer = agent.call(messages);
            return answer == null ? null : answer.getText();
        } catch (Exception e) {
            throw new IllegalStateException("SpringAI 续跑失败：" + e.getMessage(), e);
        }
    }

    /**
     * 组装主代理输入：问题 + 子代理摘要（摘要进上下文，原始片段不进）。
     */
    private String buildUserInput(String query, String summary) {
        if (summary == null || summary.isBlank()) {
            return query;
        }
        return "用户问题：" + query + "\n\n子代理资料摘要：\n" + summary;
    }

    /**
     * 非流式：一次推理拿到完整答案。
     */
    private String callAnswer(ReactAgent agent, String userInput) {
        try {
            AssistantMessage message = agent.call(new UserMessage(userInput));
            return message == null ? null : message.getText();
        } catch (Exception e) {
            throw new IllegalStateException("SpringAI 推理失败：" + e.getMessage(), e);
        }
    }

    /**
     * 流式：逐消息回调 token；消息若为累积文本则只推增量。
     */
    private String streamAnswer(ReactAgent agent, String userInput, Consumer<String> onToken) {
        StringBuilder sb = new StringBuilder();
        try {
            agent.streamMessages(new UserMessage(userInput))
                    .doOnNext(m -> acceptDelta(sb, m.getText(), onToken))
                    .blockLast(Duration.ofSeconds(Math.max(1, springAiProps.getStreamTimeoutSeconds())));
        } catch (Exception e) {
            log.warn("[SpringAIEngine] 流式失败，回退一次性推理: {}", e.getMessage());
            if (sb.isEmpty()) {
                return callAnswer(agent, userInput);
            }
        }
        return sb.toString();
    }

    /**
     * 增量去重：框架可能回「累积全文」或「增量片段」，统一折算成 delta 回调。
     */
    private void acceptDelta(StringBuilder sb, String text, Consumer<String> onToken) {
        if (text == null || text.isEmpty()) {
            return;
        }
        String delta;
        if (text.startsWith(sb.toString())) {
            delta = text.substring(sb.length());
            sb.setLength(0);
            sb.append(text);
        } else {
            delta = text;
            sb.append(text);
        }
        if (!delta.isEmpty()) {
            try {
                onToken.accept(delta);
            } catch (Exception e) {
                log.debug("[SpringAIEngine] onToken 回调异常（SSE 已断开？）: {}", e.getMessage());
            }
        }
    }

    /** 摘要截断（上下文隔离预算）。 */
    private String truncate(String summary) {
        if (summary == null) {
            return null;
        }
        int max = springAiProps.getSummaryMaxChars();
        return max > 0 && summary.length() > max ? summary.substring(0, max) + "…" : summary;
    }

    /** 合并子代理用量。 */
    private Usage mergeUsage(List<Usage> usages) {
        int p = 0, c = 0, t = 0;
        for (Usage u : usages) {
            if (u == null) {
                continue;
            }
            p += u.promptTokens();
            c += u.completionTokens();
            t += u.totalTokens();
        }
        return Usage.of(p, c, t);
    }
}
