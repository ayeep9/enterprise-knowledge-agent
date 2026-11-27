package com.rag.gateway.slo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.dto.request.ChatRequest;
import com.rag.common.dto.response.ChatResponse;
import com.rag.common.tenant.TenantContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import com.rag.gateway.chat.ChatService;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * SLO 请求执行器单测（P31 门禁②③④⑤）：开关回退、热点缓存旁路/限流、优先级拒绝、超时、
 * 慢池路由、引擎模型回填、跨线程租户上下文恢复。
 */
@SuppressWarnings({"unchecked", "rawtypes"})
class SloExecutionServiceTest {

    private SloProperties properties;

    private SloThreadPoolManager poolManager;

    private SloPriorityService priorityService;

    private ChatService chatService;

    private SloHotkeyBypassCache bypassCache;

    private SlowQueryRegistry slowQueryRegistry;

    private SloExecutionService service;

    @BeforeEach
    void setUp() {
        properties = new SloProperties();
        SloRuleEvaluator evaluator = new SloRuleEvaluator(properties);
        poolManager = mock(SloThreadPoolManager.class);
        priorityService = mock(SloPriorityService.class);
        chatService = mock(ChatService.class);
        bypassCache = new SloHotkeyBypassCache(properties);
        slowQueryRegistry = new SlowQueryRegistry();
        ObjectProvider<MeterRegistry> registryProvider = mock(ObjectProvider.class);
        when(registryProvider.getIfAvailable()).thenReturn(null);
        ObjectProvider<StringRedisTemplate> redisProvider = mock(ObjectProvider.class);
        when(redisProvider.getIfAvailable()).thenReturn(null);
        service = new SloExecutionService(properties, evaluator, priorityService, poolManager,
                new SloWindowStats(properties), new HotKeyDetector(properties, redisProvider), bypassCache,
                slowQueryRegistry, new SloMetrics(registryProvider), chatService);
        TenantContext.clear();
    }

    @Test
    @DisplayName("SLO 关闭时直连 ChatService，不进入线程池（软回滚）")
    void disabledDirect() {
        properties.setEnabled(false);
        when(chatService.chat(any(), anyString(), anyString())).thenReturn(response("基线回复", 10));

        ChatResponse response = service.chat(request("如何报销"), ctx());

        assertThat(response.getReply()).isEqualTo("基线回复");
        verify(poolManager, never()).pick(any(Boolean.class));
        verify(chatService).chat(eq(99L), eq("如何报销"), anyString());
    }

    @Test
    @DisplayName("上下文缺失时直连 ChatService")
    void nullContextDirect() {
        when(chatService.chat(any(), anyString(), anyString())).thenReturn(response("ok", 10));
        service.chat(request("你好"), null);
        verify(poolManager, never()).pick(any(Boolean.class));
    }

    @Test
    @DisplayName("热点命中且有旁路缓存：直接返回缓存、标记 BYPASS，不调用问答链")
    void hotkeyBypassFromCache() {
        properties.getHotkey().setThreshold(1);
        bypassCache.put("tenant-a|alice|如何报销", "热点缓存答案");

        ChatResponse response = service.chat(request("如何报销"), ctx());

        assertThat(response.getReply()).isEqualTo("热点缓存答案");
        assertThat(response.getAgentSteps()).extracting(ChatResponse.AgentStep::type).containsExactly("BYPASS");
        verify(chatService, never()).chat(any(), anyString(), anyString());
    }

    @Test
    @DisplayName("热点命中且无缓存：1014 限流拒绝")
    void hotkeyRejected() {
        properties.getHotkey().setThreshold(1);

        assertThatThrownBy(() -> service.chat(request("如何报销"), ctx()))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.SLO_HOTKEY_REJECTED);
    }

    @Test
    @DisplayName("普通用户池饱和：1012 拒绝，不占用核心线程")
    void saturatedLowPriorityRejected() {
        PriorityThreadPoolExecutor pool = mock(PriorityThreadPoolExecutor.class);
        when(poolManager.pick(false)).thenReturn(pool);
        when(poolManager.submit(eq(pool), anyInt(), any(Callable.class)))
                .thenThrow(new RejectedExecutionException("slo-normal queue full"));

        assertThatThrownBy(() -> service.chat(request("普通问题"), ctx()))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.SLO_PRIORITY_REJECTED);
        verify(chatService, never()).chat(any(), anyString(), anyString());
    }

    @Test
    @DisplayName("高优先级池饱和：直通执行保证运维/管理员可用")
    void saturatedHighPriorityDirect() {
        PriorityThreadPoolExecutor pool = mock(PriorityThreadPoolExecutor.class);
        when(poolManager.pick(false)).thenReturn(pool);
        when(poolManager.submit(eq(pool), anyInt(), any(Callable.class)))
                .thenThrow(new RejectedExecutionException("queue full"));
        when(chatService.chat(any(), anyString(), anyString())).thenReturn(response("管理员回复", 10));
        SloRequestContext ctx = ctx();
        ctx.setPriority(0);

        ChatResponse response = service.chat(request("运维排查"), ctx);

        assertThat(response.getReply()).isEqualTo("管理员回复");
        assertThat(ctx.getPool()).isEqualTo("direct");
    }

    @Test
    @DisplayName("池内执行超时：1015 且取消任务")
    void timeoutCancelled() throws Exception {
        PriorityThreadPoolExecutor pool = mock(PriorityThreadPoolExecutor.class);
        Future<ChatResponse> future = mock(Future.class);
        when(future.get(any(Long.class), any(java.util.concurrent.TimeUnit.class))).thenThrow(new TimeoutException());
        when(poolManager.pick(false)).thenReturn(pool);
        when(poolManager.submit(eq(pool), anyInt(), any(Callable.class))).thenReturn(future);

        assertThatThrownBy(() -> service.chat(request("慢问题"), ctx()))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.SLO_TIMEOUT);
        verify(future).cancel(true);
    }

    @Test
    @DisplayName("已登记慢问题走慢池；执行慢于阈值后自动登记")
    void slowPoolRouted() throws Exception {
        slowQueryRegistry.markSlow("tenant-a", "慢问题");
        PriorityThreadPoolExecutor slowPool = mock(PriorityThreadPoolExecutor.class);
        when(poolManager.pick(true)).thenReturn(slowPool);
        when(poolManager.submit(eq(slowPool), anyInt(), any(Callable.class)))
                .thenReturn(completed(response("慢答案", 1500)));
        SloRequestContext ctx = ctx();

        ChatResponse response = service.chat(request("慢问题"), ctx);

        assertThat(response.getReply()).isEqualTo("慢答案");
        assertThat(ctx.getPool()).isEqualTo("slow");
        assertThat(ctx.isSlow()).isTrue();
        verify(poolManager, never()).pick(false);
        assertThat(slowQueryRegistry.isSlow("tenant-a", "另一个问题")).isFalse();
    }

    @Test
    @DisplayName("从 ENGINE 步骤回填 engine/model 维度，供后续 Filter 打点")
    void fillEngineAndModel() throws Exception {
        PriorityThreadPoolExecutor pool = mock(PriorityThreadPoolExecutor.class);
        when(poolManager.pick(false)).thenReturn(pool);
        ChatResponse chatResponse = response("答案", 100);
        chatResponse.setAgentSteps(List.of(new ChatResponse.AgentStep("ENGINE",
                Map.of("engine", "spring-ai-alibaba", "model", "sa-main", "fallback", false))));
        when(poolManager.submit(eq(pool), anyInt(), any(Callable.class))).thenReturn(completed(chatResponse));
        SloRequestContext ctx = ctx();

        service.chat(request("问题"), ctx);

        assertThat(ctx.getEngineMode()).isEqualTo("spring-ai-alibaba");
        assertThat(ctx.getModelId()).isEqualTo("sa-main");
    }

    @Test
    @DisplayName("池线程继承请求线程租户状态（含 P30 灰度开关），执行后清理")
    void tenantStatePropagated() throws Exception {
        PriorityThreadPoolExecutor pool = mock(PriorityThreadPoolExecutor.class);
        when(poolManager.pick(false)).thenReturn(pool);
        AtomicReference<Boolean> enabled = new AtomicReference<>();
        AtomicReference<String> tenant = new AtomicReference<>();
        AtomicReference<String> leaked = new AtomicReference<>("unset");
        when(poolManager.submit(eq(pool), anyInt(), any(Callable.class))).thenAnswer(inv -> {
            Callable<ChatResponse> task = inv.getArgument(2);
            FutureTask<ChatResponse> futureTask = new FutureTask<>(task);
            Thread thread = new Thread(futureTask, "slo-normal-test");
            thread.start();
            return futureTask;
        });
        when(chatService.chat(any(), anyString(), anyString())).thenAnswer(inv -> {
            enabled.set(TenantContext.isEnabled());
            tenant.set(TenantContext.currentTenant());
            leaked.set(Thread.currentThread().getName());
            return response("租户答案", 30);
        });
        TenantContext.set("tenant-a", false, true);

        service.chat(request("问题"), ctx());

        assertThat(leaked.get()).isEqualTo("slo-normal-test");
        assertThat(tenant.get()).isEqualTo("tenant-a");
        assertThat(enabled.get()).isFalse();
    }

    private static ChatRequest request(String message) {
        ChatRequest request = new ChatRequest();
        request.setSessionId(99L);
        request.setMessage(message);
        return request;
    }

    private static SloRequestContext ctx() {
        SloRequestContext ctx = new SloRequestContext();
        ctx.setTenantId("tenant-a");
        ctx.setUserId("alice");
        ctx.setTraceId("trace-1");
        ctx.setPriority(2);
        return ctx;
    }

    private static ChatResponse response(String reply, long latencyMs) {
        ChatResponse response = new ChatResponse();
        response.setReply(reply);
        response.setLatencyMs(latencyMs);
        return response;
    }

    private static Future<ChatResponse> completed(ChatResponse response) throws Exception {
        FutureTask<ChatResponse> task = new FutureTask<>(() -> response);
        task.run();
        return task;
    }
}