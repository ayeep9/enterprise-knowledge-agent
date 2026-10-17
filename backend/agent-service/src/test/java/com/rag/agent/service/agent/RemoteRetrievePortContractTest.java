package com.rag.agent.service.agent;

import com.rag.agent.feign.RagRetrieveFeignClient;
import com.rag.rag.retrieve.HybridChunk;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.when;

/**
 * ============================================================================
 * P4-1 跨服务契约测试：agent→rag /internal/retrieve 响应还原（Mock Feign 客户端）
 * ----------------------------------------------------------------------------
 * Mock RagRetrieveFeignClient 返回 rag-rag 的 JSON 形状，验证 RemoteRetrievePort
 * 正确把 chunks 还原为 HybridChunk（docId/chunkIndex/title/content）。
 */
class RemoteRetrievePortContractTest {

    @Test
    void rebuildsChunksFromRemoteJsonShape() {
        RagRetrieveFeignClient feign = Mockito.mock(RagRetrieveFeignClient.class);
        Map<String, Object> remoteResp = Map.of(
                "hitCount", 1,
                "chunks", List.of(Map.of(
                        "docId", 42, "chunkIndex", 3,
                        "title", "员工手册", "content", "请假需审批")));
        when(feign.retrieve(anyMap())).thenReturn(remoteResp);

        RemoteRetrievePort port = new RemoteRetrievePort(feign);
        List<HybridChunk> out = port.retrieve("请假流程", Set.of(42L));

        assertEquals(1, out.size());
        assertEquals(42L, out.get(0).docId());
        assertEquals(3, out.get(0).chunkIndex());
        assertEquals("员工手册", out.get(0).title());
        assertEquals("请假需审批", out.get(0).content());
    }

    @Test
    void emptyChunksReturnsEmptyList() {
        RagRetrieveFeignClient feign = Mockito.mock(RagRetrieveFeignClient.class);
        when(feign.retrieve(anyMap())).thenReturn(Map.of("hitCount", 0, "chunks", List.of()));
        RemoteRetrievePort port = new RemoteRetrievePort(feign);
        assertEquals(0, port.retrieve("无关", Set.of()).size());
    }
}
