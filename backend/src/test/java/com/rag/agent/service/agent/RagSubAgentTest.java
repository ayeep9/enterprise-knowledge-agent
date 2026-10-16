package com.rag.agent.service.agent;

import com.rag.agent.service.llm.ModelGateway;
import com.rag.agent.service.llm.Usage;
import com.rag.agent.service.obs.TokenUsageRecorder;
import com.rag.agent.service.retrieve.HybridChunk;
import com.rag.agent.service.retrieve.HybridRetriever;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

/**
 * RagSubAgent 单元测试：摘要 200 字截断 + 零命中拒答兜底。
 */
class RagSubAgentTest {

    /** 混合检索 mock */
    private final HybridRetriever retriever = Mockito.mock(HybridRetriever.class);

    /** LLM 网关 mock */
    private final ModelGateway gateway = Mockito.mock(ModelGateway.class);

    /** 留痕 mock */
    private final TokenUsageRecorder recorder = Mockito.mock(TokenUsageRecorder.class);

    /** 被测 */
    private final RagSubAgent sub = new RagSubAgent(retriever, gateway, recorder);

    /**
     * 一条模拟命中片段。
     *
     * @return HybridChunk
     */
    private HybridChunk oneChunk() {
        return new HybridChunk(1L, 0, "员工手册", "请假需提交申请并经主管审批", 0, 0, 0, "vector");
    }

    @Test
    void summary_truncatedTo200Chars() {
        when(retriever.retrieve(Mockito.anyString(), Mockito.anySet())).thenReturn(List.of(oneChunk()));
        // 模型返回 500 字超长摘要
        String longAnswer = "测".repeat(500);
        when(gateway.chat(anyList())).thenReturn(
                new ModelGateway.ChatResult(longAnswer, Usage.EMPTY));

        SubAgentResult r = sub.run("请假流程", Set.of(1L));

        assertFalse(r.zeroHit());
        assertEquals(RagSubAgent.SUMMARY_MAX_CHARS, r.summary().length(),
                "摘要必须硬截断到 200 字");
        assertEquals(List.of(1L), r.hitDocIds());
    }

    @Test
    void zeroHit_returnsRefusalSummary() {
        when(retriever.retrieve(Mockito.anyString(), Mockito.anySet())).thenReturn(List.of());
        // 零命中时不应再调 LLM（直接兜底），保险起见任意返回都覆盖
        when(gateway.chat(anyList())).thenReturn(
                new ModelGateway.ChatResult("无关内容", Usage.EMPTY));

        SubAgentResult r = sub.run("完全无关的问题", Set.of(1L));

        assertTrue(r.zeroHit(), "零命中标记必须为 true");
        assertTrue(r.summary().contains("未提及"), "零命中摘要应为拒答语: " + r.summary());
        assertTrue(r.hitDocIds().isEmpty());
    }

    @Test
    void truncateSummary_staticFallback() {
        assertEquals("资料未提及", RagSubAgent.truncateSummary(null));
        assertEquals("资料未提及", RagSubAgent.truncateSummary("   "));
        String s = RagSubAgent.truncateSummary("短答案");
        assertEquals("短答案", s);
    }
}
