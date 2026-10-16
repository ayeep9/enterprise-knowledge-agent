package com.rag.agent.service.agent;

import com.rag.agent.config.AgentProperties;
import com.rag.agent.config.ApprovalProperties;
import com.rag.agent.repository.DocumentRepository;
import com.rag.agent.service.llm.ModelGateway;
import com.rag.agent.service.obs.BadCaseService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * MainAgent 高危删除 docId 确定性解析单元测试（演示级缺口修复）。
 * 覆盖：显式编号 / 无编号 / 超范围编号三类输入，以及「无编号不创建审批单」路径。
 */
class MainAgentDocIdParsingTest {

    /**
     * 显式编号解析。
     */
    @Test
    void explicitNumber_parsesDocId() {
        assertEquals(6L, MainAgent.parseDeleteDocId("删除文档 6"));
        assertEquals(3L, MainAgent.parseDeleteDocId("帮我删除doc#3"));
        assertEquals(12L, MainAgent.parseDeleteDocId("删掉文档12"));
        assertEquals(1L, MainAgent.parseDeleteDocId("帮我删除文档 1"));
    }

    /**
     * 无显式编号 → null（调用方转报错，不回退 -1）。
     */
    @Test
    void noNumber_returnsNull() {
        assertNull(MainAgent.parseDeleteDocId("删除文档"));
        assertNull(MainAgent.parseDeleteDocId("帮我删除一下文档"));
        assertNull(MainAgent.parseDeleteDocId(null));
    }

    /**
     * 超范围编号：解析本身正确取出数字（存在性校验在 handleHighRisk 标注）。
     */
    @Test
    void outOfRangeNumber_stillParsed() {
        assertEquals(999L, MainAgent.parseDeleteDocId("删除文档 999"));
    }

    /**
     * 无编号高危请求：不创建审批单，正常收尾并返回明确错误话术。
     */
    @Test
    void noNumber_highRiskFlow_doesNotCreateApproval() {
        ModelGateway gateway = Mockito.mock(ModelGateway.class);
        RagSubAgent ragSub = Mockito.mock(RagSubAgent.class);
        WeatherSubAgent weatherSub = Mockito.mock(WeatherSubAgent.class);
        HumanApprovalService approvalService = Mockito.mock(HumanApprovalService.class);
        AgentStateMachine stateMachine = new AgentStateMachine();
        AgentContextService ctxService = Mockito.mock(AgentContextService.class);
        BadCaseService badCase = Mockito.mock(BadCaseService.class);
        AgentProperties props = new AgentProperties();
        ApprovalProperties approvalProps = new ApprovalProperties();
        DocumentRepository docRepo = Mockito.mock(DocumentRepository.class);

        MainAgent agent = new MainAgent(gateway, ragSub, weatherSub, approvalService,
                stateMachine, ctxService, badCase, props, approvalProps, docRepo);

        MainAgent.MainAgentResult r = agent.run("t-1", 1L, "alice", "删除文档", Set.of(1L));

        assert r.approvalId() == null;
        assert r.reply().contains("无法识别要删除的文档编号");
        // 未创建任何审批单、未查询文档表
        verify(approvalService, never()).createRequest(anyString(), anyString(), anyString(),
                Mockito.anyMap(), anyString(), anyString());
        verify(docRepo, never()).existsById(anyLong());
    }
}
