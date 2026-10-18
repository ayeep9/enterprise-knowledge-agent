package com.rag.agent.service.agent;

import com.rag.common.config.AgentProperties;
import com.rag.agent.config.ApprovalProperties;
import com.rag.common.entity.ApprovalEntity;
import com.rag.common.repository.DocumentRepository;
import com.rag.common.llm.ModelGateway;
import com.rag.common.llm.Usage;
import com.rag.common.obs.BadCaseService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ============================================================================
 * 主代理 MainAgent（P3：意图路由 + 子代理编排 + HITL 挂起）
 * ----------------------------------------------------------------------------
 * 编排逻辑（与 P2 自由 ReActLoop 并行存在，本类为 P3 新链路入口）：
 *   1. 意图路由：HIGH_RISK / WEATHER / CHITCHAT / RAG（演示确定性规则）；
 *   2. RAG 意图 → 调 {@link RagSubAgent}（独立提示词/独立消息缓冲，只拿 ≤200 字摘要）；
 *      WEATHER 意图 → 调 {@link WeatherSubAgent}；
 *      CHITCHAT → 主代理直接闲聊回答；
 *      HIGH_RISK（删除类）→ 落 approvals 表 PENDING，状态机挂起 WAITING_APPROVAL，
 *        返回「高危操作需审批：…审批编号 N」，等待 HumanApprovalService.approve 恢复；
 *   3. 主代理仅基于子代理摘要做最终合成（检索片段/天气 JSON 不进主上下文）。
 *
 * 上下文隔离方案：
 *   子代理自建消息缓冲并只回 {@link SubAgentResult#summary()}；主代理上下文里
 *   永远只有「用户问题 + 一行摘要」，天然隔离检索噪声与子代理幻觉。
 *
 * 演示代码（Demo）：意图路由用关键词规则；
 * 生产推荐写法（Prod）：意图分类改 LLM function calling / 小分类模型，
 *   并支持多子代理并行（CompletableFuture）与多轮工具组合。
 */
@Slf4j
@Component
public class MainAgent {

    /** 主代理合成 system 提示（只能基于子代理摘要作答） */
    private static final String MAIN_SYSTEM =
            "你是主代理（Main Agent）。你不直接检索知识库、也不调用外部工具，"
            + "只能依据「子代理返回的资料摘要」回答用户。规则："
            + "1) 仅使用摘要中的信息作答；2) 摘要提示资料未提及/无结果时，明确告知"
            + "用户暂未找到相关资料，不要编造；3) 用简洁中文直接回答，不要复述规则。";

    /** 闲聊 system 提示 */
    private static final String CHITCHAT_SYSTEM =
            "你是企业知识库助手，用简洁中文友好回应用户的问候与闲聊。"
            + "若用户的问题其实涉及公司制度、产品、运维等内部事务，提示用户直接提问。";

    /** 高危意图：删除类关键词 + docId 数字 */
    private static final Pattern HIGH_RISK = Pattern.compile("(删除|删掉|移除)");

    /** 天气类关键词（演示确定性路由） */
    private static final String[] WEATHER_KW =
            {"天气", "气温", "下雨", "降水", "weather", "温度多少", "冷不冷", "热不热", " degrees"};

    /** 闲聊类关键词 */
    private static final String[] CHITCHAT_KW =
            {"你好", "您好", "hi", "hello", "嗨", "谢谢", "感谢", "再见", "早上好", "下午好", "晚上好"};

    /** LLM 网关（合成 + 闲聊直答） */
    private final ModelGateway gateway;

    /** RAG 子代理 */
    private final RagSubAgent ragSub;

    /** 天气子代理 */
    private final WeatherSubAgent weatherSub;

    /** 人工审批服务 */
    private final HumanApprovalService approvalService;

    /** 状态机 */
    private final AgentStateMachine stateMachine;

    /** 上下文持久化 */
    private final AgentContextService ctxService;

    /** 坏例登记 */
    private final BadCaseService badCase;

    /** Agent 参数 */
    private final AgentProperties props;

    /** 审批参数 */
    private final ApprovalProperties approvalProps;

    /** 文档仓库（审批前校验目标 docId 是否存在，演示确定性兜底） */
    private final DocumentRepository docRepo;

    /**
     * Spring 构造注入。
     */
    public MainAgent(ModelGateway gateway,
                     RagSubAgent ragSub,
                     WeatherSubAgent weatherSub,
                     HumanApprovalService approvalService,
                     AgentStateMachine stateMachine,
                     AgentContextService ctxService,
                     BadCaseService badCase,
                     AgentProperties props,
                     ApprovalProperties approvalProps,
                     DocumentRepository docRepo) {
        this.gateway = gateway;
        this.ragSub = ragSub;
        this.weatherSub = weatherSub;
        this.approvalService = approvalService;
        this.stateMachine = stateMachine;
        this.ctxService = ctxService;
        this.badCase = badCase;
        this.props = props;
        this.approvalProps = approvalProps;
        this.docRepo = docRepo;
    }

    /**
     * 跑一轮主代理编排。
     *
     * @param traceId      链路/任务 ID
     * @param sessionId    会话 ID
     * @param userId       用户 ID
     * @param query        用户原始问题
     * @param visibleDocIds 用户可见 doc_id 集合
     * @return 编排结果（approvalId 非空表示已挂起待审批）
     */
    public MainAgentResult run(String traceId, Long sessionId, String userId,
                               String query, Set<Long> visibleDocIds) {
        return run(traceId, sessionId, userId, query, visibleDocIds, null);
    }

    /**
     * P5-C：流式编排重载。onToken 非空时，最终答案走 LLM stream=true 逐 token 回调；
     * onToken 为 null 时与 P3 原 run() 完全一致（零回归）。
     *
     * @param onToken 逐 token 回调（agent/gateway 直接转 SSE delta）；null=同步
     */
    public MainAgentResult run(String traceId, Long sessionId, String userId,
                               String query, Set<Long> visibleDocIds,
                               java.util.function.Consumer<String> onToken) {
        long start = System.currentTimeMillis();
        List<Usage> usages = new ArrayList<>();
        List<ReActLoop.ReActStep> steps = new ArrayList<>();

        // 0) 初始化上下文：IDLE → RUNNING
        AgentContext ctx = new AgentContext();
        ctx.setTaskId(traceId);
        ctx.setSessionId(sessionId);
        ctx.setUserId(userId);
        ctx.setOriginalQuery(query);
        ctx.setMaxSteps(props.getMaxSteps());
        ctx.setVisibleDocIds(new ArrayList<>(visibleDocIds));
        stateMachine.transition(ctx, AgentState.RUNNING);
        ctxService.save(ctx);

        // 1) 意图路由（演示确定性规则）
        String intent = detectIntent(query);
        ctx.setIntent(intent);
        steps.add(new ReActLoop.ReActStep("DECISION",
                new LinkedHashMap<>(Map.of("intent", intent, "reason", intentReason(intent)))));

        try {
            // 2) HIGH_RISK：挂起等待人工审批
            if ("HIGH_RISK".equals(intent)) {
                return handleHighRisk(ctx, query, steps, usages, start);
            }

            String summary = null;
            // 3) 子代理调度
            if ("WEATHER".equals(intent)) {
                SubAgentResult sr = weatherSub.run(query);
                usages.add(sr.usage());
                summary = sr.summary();
                steps.add(new ReActLoop.ReActStep("SUB_AGENT",
                        Map.of("subAgent", "WEATHER", "summary", sr.summary())));
            } else if ("RAG".equals(intent)) {
                SubAgentResult sr = ragSub.run(query, visibleDocIds);
                usages.add(sr.usage());
                summary = sr.summary();
                if (sr.zeroHit()) {
                    // 坏例规则：授权库零命中（应补充文档或改写问题）
                    badCase.recordZeroHit(query);
                }
                steps.add(new ReActLoop.ReActStep("SUB_AGENT",
                        Map.of("subAgent", "RAG", "summary", sr.summary())));
            }

            // 4) 主代理最终合成（CHITCHAT 无子代理，直接问答）
            String finalAnswer;
            if ("CHITCHAT".equals(intent)) {
                // P5-C：onToken 非空时逐 token 真流式，否则原同步 chat
                ModelGateway.ChatResult r = onToken != null
                        ? gateway.streamChat(List.of(
                                new ModelGateway.ChatMessage("system", CHITCHAT_SYSTEM),
                                new ModelGateway.ChatMessage("user", query)), onToken)
                        : gateway.chat(List.of(
                                new ModelGateway.ChatMessage("system", CHITCHAT_SYSTEM),
                                new ModelGateway.ChatMessage("user", query)));
                usages.add(r.usage());
                finalAnswer = r.answer() == null ? "" : r.answer().trim();
            } else {
                finalAnswer = synthesize(query, summary, usages, onToken);
            }

            steps.add(new ReActLoop.ReActStep("ANSWER", Map.of("mode", "agent")));
            stateMachine.transition(ctx, AgentState.COMPLETED);
            ctxService.save(ctx);
            ctxService.delete(traceId); // 正常完成，清理挂起上下文
            long latency = System.currentTimeMillis() - start;
            log.info("[MainAgent] 完成 intent={}, latencyMs={}, tokens={}",
                    intent, latency, mergeUsage(usages).totalTokens());
            return new MainAgentResult(finalAnswer, steps, mergeUsage(usages), null, latency);
        } catch (Exception e) {
            log.error("[MainAgent] 编排异常 traceId={}", traceId, e);
            badCase.recordLlmError(query, e.getMessage());
            try {
                stateMachine.transition(ctx, AgentState.FAILED);
            } catch (Exception ignored) {
                // 已终态不再掩盖原异常
            }
            ctxService.save(ctx);
            return new MainAgentResult("Agent 推理失败：" + e.getMessage(),
                    steps, mergeUsage(usages), null, System.currentTimeMillis() - start);
        }
    }

    /**
     * 高危意图处理：RUNNING → TOOL_WAIT → WAITING_APPROVAL，落审批单并挂起。
     * 若消息中无法确定性解析出文档编号，则不创建审批单，明确报错并正常收尾。
     *
     * @param ctx      Agent 上下文
     * @param query    用户问题
     * @param steps    步骤轨迹（就地追加）
     * @param usages   token 用量
     * @param start    起始时间戳
     * @return 结果（approvalId 非空=已挂起待审批；null=报错收尾）
     */
    private MainAgentResult handleHighRisk(AgentContext ctx, String query,
                                           List<ReActLoop.ReActStep> steps,
                                           List<Usage> usages, long start) {
        Long docId = parseDeleteDocId(query);

        // 1) 无法识别显式文档编号：不挂起审批，明确报错（演示确定性兜底，杜绝 -1 误删）
        if (docId == null) {
            String reply = "高危操作解析失败：无法识别要删除的文档编号。"
                    + "请明确指定文档 ID（例如「删除文档 6」）。";
            steps.add(new ReActLoop.ReActStep("ANSWER",
                    Map.of("mode", "agent", "note", "docid-unresolved")));
            stateMachine.transition(ctx, AgentState.COMPLETED);
            ctxService.save(ctx);
            log.info("[MainAgent] HIGH_RISK 但未识别到文档编号，直接报错 taskId={}", ctx.getTaskId());
            return new MainAgentResult(reply, steps, mergeUsage(usages),
                    null, System.currentTimeMillis() - start);
        }

        // 2) 审批前确定性校验：目标文档是否存在，不存在则在审批原因中如实标注
        boolean exists = true;
        try {
            exists = docRepo.existsById(docId);
        } catch (Exception e) {
            // 演示代码：DB 不可达不阻断审批流，仅按存在处理（生产应熔断）
            log.warn("[MainAgent] 文档存在性查询失败，按存在处理: {}", e.getMessage());
        }
        String reason = query + (exists ? "" : "（注意：系统中未找到 docId=" + docId
                + " 的文档，审批后执行将报「文档不存在」，请核对编号）");

        // 3) RUNNING → TOOL_WAIT → WAITING_APPROVAL
        stateMachine.transition(ctx, AgentState.TOOL_WAIT);
        ApprovalEntity approval = approvalService.createRequest(
                ctx.getTaskId(), ctx.getUserId(), "delete_doc",
                Map.of("docId", docId),
                "doc#" + docId,
                reason);
        stateMachine.transition(ctx, AgentState.WAITING_APPROVAL);
        ctxService.save(ctx); // 挂起态持久化 Redis，approve 时恢复

        String reply = "高危操作需人工审批：删除文档 docId=" + docId
                + "（将永久删除其切片、原文件、权限与元数据，不可恢复）。"
                + "审批编号 " + approval.getApprovalId()
                + "，管理员审批后调用 POST /api/approvals/" + approval.getApprovalId() + "/approve 恢复执行。";
        steps.add(new ReActLoop.ReActStep("ANSWER",
                Map.of("mode", "agent", "note", "approval-pending",
                        "approvalId", approval.getApprovalId())));
        log.info("[MainAgent] HIGH_RISK 挂起 approvalId={}, taskId={}, docId={}, exists={}",
                approval.getApprovalId(), ctx.getTaskId(), docId, exists);
        return new MainAgentResult(reply, steps, mergeUsage(usages),
                approval.getApprovalId(), System.currentTimeMillis() - start);
    }

    /**
     * 主代理合成：仅基于子代理摘要生成最终答案（LLM 失败兜底=摘要本身）。
     *
     * @param query   用户问题
     * @param summary 子代理摘要
     * @param usages  用量收集器（就地追加）
     * @return 最终答案
     */
    private String synthesize(String query, String summary, List<Usage> usages) {
        return synthesize(query, summary, usages, null);
    }

    /**
     * P5-C：合成（onToken 非空时走 streamChat 逐 token，否则原同步）。
     */
    private String synthesize(String query, String summary, List<Usage> usages,
                              java.util.function.Consumer<String> onToken) {
        try {
            List<ModelGateway.ChatMessage> msgs = List.of(
                    new ModelGateway.ChatMessage("system", MAIN_SYSTEM),
                    new ModelGateway.ChatMessage("user",
                            "用户问题：" + query + "\n\n子代理资料摘要：\n" + summary));
            ModelGateway.ChatResult r = onToken != null
                    ? gateway.streamChat(msgs, onToken)
                    : gateway.chat(msgs);
            usages.add(r.usage());
            String ans = r.answer();
            return ans == null || ans.isBlank() ? summary : ans.trim();
        } catch (Exception e) {
            log.warn("[MainAgent] 合成失败，兜底用子代理摘要: {}", e.getMessage());
            badCase.recordLlmError(query, "主代理合成失败: " + e.getMessage());
            return summary;
        }
    }

    /**
     * 意图识别（演示确定性规则：高危 > 天气 > 闲聊 > RAG）。
     *
     * @param query 用户问题
     * @return 意图标签
     */
    String detectIntent(String query) {
        if (query == null) {
            return "RAG";
        }
        String q = query.toLowerCase();
        if (HIGH_RISK.matcher(query).find()) {
            return "HIGH_RISK";
        }
        for (String kw : WEATHER_KW) {
            if (q.contains(kw)) {
                return "WEATHER";
            }
        }
        for (String kw : CHITCHAT_KW) {
            if (q.contains(kw)) {
                return "CHITCHAT";
            }
        }
        return "RAG";
    }

    /**
     * 意图原因（DECISION 事件 detail.reason）。
     *
     * @param intent 意图
     * @return 人读原因
     */
    private String intentReason(String intent) {
        return switch (intent) {
            case "HIGH_RISK" -> "检测到删除类高危动作，需人工审批后执行";
            case "WEATHER" -> "问题含天气/气温类关键词，路由天气子代理";
            case "CHITCHAT" -> "问候/致谢类闲聊，主代理直接回答";
            default -> "内部知识类问题，路由 RAG 子代理检索后作答";
        };
    }

    /**
     * 从删除类问句确定性解析目标文档编号（演示规则，不依赖小模型抽取）。
     * 匹配「删除/删掉/移除/文档/doc#/id」关键字后 6 个非数字字符以内的首个数字，
     * 如「删除文档 5」→ 5、「帮我删除doc#3」→ 3、「删除文档」→ null。
     *
     * @param query 用户问题
     * @return 文档编号；未携带显式编号返回 null（调用方转报错，绝不回退 -1）
     */
    static Long parseDeleteDocId(String query) {
        if (query == null) {
            return null;
        }
        Matcher m = Pattern.compile("(?:删除|删掉|移除|文档|doc\\s*#?|id)\\D{0,6}?(\\d+)")
                .matcher(query);
        return m.find() ? Long.parseLong(m.group(1)) : null;
    }

    /**
     * 合并 token 用量。
     *
     * @param usages 各段用量
     * @return 合计
     */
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

    /**
     * 主代理编排结果。
     *
     * @param reply       最终答案（或审批挂起提示语）
     * @param steps       步骤轨迹（含 SUB_AGENT 事件）
     * @param usage       token 用量合计
     * @param approvalId  挂起审批单号（null=已正常完成）
     * @param latencyMs   总耗时
     */
    public record MainAgentResult(String reply, List<ReActLoop.ReActStep> steps,
                                  Usage usage, Long approvalId, long latencyMs) {
    }
}
