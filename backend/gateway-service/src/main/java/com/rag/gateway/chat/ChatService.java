package com.rag.gateway.chat;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.IdGenerator;
import com.rag.agent.service.agent.MainAgent;
import com.rag.common.dto.response.ChatResponse;
import com.rag.common.entity.DocPermissionEntity;
import com.rag.common.repository.DocPermissionRepository;
import com.rag.common.repository.DocumentRepository;
import com.rag.common.llm.TokenCounter;
import com.rag.common.llm.Usage;
import com.rag.common.obs.MetricsService;
import com.rag.rag.retrieve.PermissionFilter;
import com.rag.common.session.SessionService;
import com.rag.common.tenant.TenantContext;
import com.rag.gateway.tenant.TenantQuotaService;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ============================================================================
 * 问答服务 ChatService（P3：接入 MainAgent 子代理编排 + HITL + 可观测埋点）
 * ----------------------------------------------------------------------------
 * 链路：
 *   会话校验 → 落库 user 消息 → 权限集合解析
 *   → 无权限文档：固定话术
 *   → 有权限文档：{@link MainAgent} 意图路由（RAG/WEATHER/CHITCHAT/HIGH_RISK）
 *     —— RAG/天气走子代理摘要隔离，高危删除挂起人工审批（approvalId 返回）
 *   → MetricsService 记录本轮请求 → 落库 assistant 消息 → 返回。
 *
 * P5-A：把「前置（会话校验/落库 user/权限解析）」与「收尾（指标/落库 assistant）」
 *       抽成 begin()/finish()，同步 chat() 与流式 stream() 共用，业务语义零变更。
 *
 * traceId：优先复用 TraceFilter 放入 MDC 的请求级 traceId，保证日志/留痕/响应一致。
 */
@Slf4j
@Service
public class ChatService {

    /** 权限仓库 */
    private final DocPermissionRepository permRepo;

    /** P3 项9：文档元数据仓库（过滤软删文档出可见集合） */
    private final DocumentRepository docRepo;

    /** 会话服务 */
    private final SessionService sessionService;

    /** 主代理调用端口（P4-1：local 进程内 MainAgent / openfeign 远程 rag-agent 18081） */
    private final AgentChatPort agentChatPort;

    /** 指标聚合（P3 可观测） */
    private final MetricsService metrics;

    /**
     * Spring 构造注入。
     */
    public ChatService(DocPermissionRepository permRepo,
                       DocumentRepository docRepo,
                       SessionService sessionService,
                       AgentChatPort agentChatPort,
                       MetricsService metrics) {
        this.permRepo = permRepo;
        this.docRepo = docRepo;
        this.sessionService = sessionService;
        this.agentChatPort = agentChatPort;
        this.metrics = metrics;
    }

    /**
     * P5-A：流式上下文（begin 产出，finish 消费）。
     * @param traceId       请求级 traceId
     * @param sessionId     会话 ID
     * @param userId        用户
     * @param visibleDocIds 可见 doc_id 集合
     * @param start         请求开始时间戳
     */
    public record StreamCtx(String traceId, Long sessionId, String userId,
                            Set<Long> visibleDocIds, long start) {}

    /**
     * 前置：会话校验 + 落库 user 消息 + 权限集合解析（与原 chat() 前半段一致）。
     *
     * @return 流式上下文；无任何可见文档时，directReply 非空（直接固定话术，无需调 agent）
     */
    public StreamCtx begin(Long sessionId, String message, String userId, StringBuilder directReply) {
        long start = System.currentTimeMillis();
        String traceId = MDC.get("traceId");
        if (traceId == null || traceId.isBlank()) {
            traceId = IdGenerator.traceId();
        }
        if (message == null || message.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "问题不能为空");
        }
        // 校验会话归属（P1 契约不变）
        sessionService.mustGetOwned(sessionId, userId);
        TenantQuotaService quota = TenantQuotaService.get();
        if (quota != null) {
            quota.consumeModel(TenantContext.currentTenant());
        }
        // 1) 用户问题落库
        sessionService.appendMessage(sessionId, "user", message, TokenCounter.estimate(message));
        // 2) 权限集合：该用户可见 doc_id（P3 项9：再过滤掉已软删）
        Set<Long> visibleDocIds = new LinkedHashSet<>();
        for (DocPermissionEntity p : permRepo.findByUserId(userId)) {
            visibleDocIds.add(p.getDocId());
        }
        if (!visibleDocIds.isEmpty()) {
            visibleDocIds = new LinkedHashSet<>(docRepo.findNonDeletedDocIds(visibleDocIds));
        }
        if (!PermissionFilter.hasAnyVisibleDoc(visibleDocIds)) {
            // 分支 A：无权限文档
            directReply.append("您当前尚未被授权访问任何知识库文档，请联系管理员授权后再试。");
            log.info("[ChatService] traceId={} 用户 {} 无任何文档权限", traceId, userId);
        }
        return new StreamCtx(traceId, sessionId, userId, visibleDocIds, start);
    }

    /**
     * 收尾：记录指标 + 落库 assistant 消息 + 组装响应（与原 chat() 后半段一致）。
     */
    public ChatResponse finish(StreamCtx ctx, String reply, Usage usage,
                               List<ChatResponse.AgentStep> steps, Long approvalId) {
        long latencyMs = System.currentTimeMillis() - ctx.start();
        // 3) 每轮请求写可观测指标
        metrics.recordRequest(latencyMs, usage);
        // 4) assistant 消息落库
        sessionService.appendMessage(ctx.sessionId(), "assistant", reply,
                usage.totalTokens() > 0 ? usage.totalTokens() : TokenCounter.estimate(reply));
        ChatResponse resp = new ChatResponse();
        resp.setTraceId(ctx.traceId());
        resp.setSessionId(ctx.sessionId());
        resp.setReply(reply);
        resp.setLatencyMs(latencyMs);
        resp.setTokens(ChatResponse.Tokens.from(usage));
        resp.setAgentSteps(steps);
        return resp;
    }

    /**
     * 执行一次完整同步问答（P3 MainAgent 链路）。
     *
     * @param sessionId 会话 ID
     * @param message   用户问题
     * @param userId    当前用户
     * @return 问答响应（含 tokens/latency/agentSteps；HIGH_RISK 时 reply 为审批提示语）
     */
    public ChatResponse chat(Long sessionId, String message, String userId) {
        StringBuilder direct = new StringBuilder();
        StreamCtx ctx = begin(sessionId, message, userId, direct);

        String reply;
        Usage usage = Usage.EMPTY;
        List<ChatResponse.AgentStep> steps;

        if (direct.length() > 0) {
            // 分支 A：无权限文档（区别于零命中）
            reply = direct.toString();
            steps = List.of(new ChatResponse.AgentStep("ANSWER", Map.of("mode", "direct")));
        } else {
            // 分支 B：MainAgent 编排（子代理隔离 + HITL 挂起）
            MainAgent.MainAgentResult result =
                    agentChatPort.run(ctx.traceId(), sessionId, userId, message, ctx.visibleDocIds());
            reply = result.reply();
            usage = result.usage();
            steps = result.steps().stream()
                    .map(s -> new ChatResponse.AgentStep(s.type(), s.detail()))
                    .toList();
            log.info("[ChatService] traceId={} Agent 完成, steps={}, tokens={}, approvalId={}",
                    ctx.traceId(), steps.size(), usage.totalTokens(), result.approvalId());
        }
        return finish(ctx, reply, usage, steps, null);
    }
}
