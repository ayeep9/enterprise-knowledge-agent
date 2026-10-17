package com.rag.gateway.doc;

import com.rag.common.dto.response.DocDTO;
import com.rag.common.dto.response.RecycleDTO;
import com.rag.gateway.feign.RagDocFeignClient;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.web.MockMultipartFile;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * ============================================================================
 * P4-1 跨服务契约测试：gateway→rag 文档端口（Mock Feign 客户端）
 * ----------------------------------------------------------------------------
 * 验证 RemoteDocOpsPort：upload 走 base64 JSON、recycle 解析 {records,total}。
 */
class RemoteDocOpsPortContractTest {

    @Test
    void recycle_parsesRecordsAndTotal() {
        RagDocFeignClient feign = Mockito.mock(RagDocFeignClient.class);
        RecycleDTO dto = Mockito.mock(RecycleDTO.class);
        when(feign.recycle(eq("alice"), anyInt(), anyInt())).thenReturn(
                Map.of("records", List.of(dto), "total", 5L));

        RemoteDocOpsPort port = new RemoteDocOpsPort(feign);
        assertEquals(1, port.listRecycle("alice", 20, 0).size());
        assertEquals(5L, port.countRecycle("alice"));
    }

    @Test
    void upload_sendsBase64() {
        RagDocFeignClient feign = Mockito.mock(RagDocFeignClient.class);
        DocDTO expected = Mockito.mock(DocDTO.class);
        when(feign.upload(any())).thenReturn(expected);

        RemoteDocOpsPort port = new RemoteDocOpsPort(feign);
        MockMultipartFile file = new MockMultipartFile(
                "file", "a.txt", "text/plain", "hello".getBytes());
        DocDTO r = port.upload(file, "t", "alice");

        assertEquals(expected, r);
        org.mockito.ArgumentCaptor<Map<String, Object>> cap =
                org.mockito.ArgumentCaptor.forClass(Map.class);
        Mockito.verify(feign).upload(cap.capture());
        Map<String, Object> body = cap.getValue();
        assertEquals("alice", body.get("ownerId"));
        assertEquals("a.txt", body.get("originalFilename"));
        String b64 = (String) body.get("base64");
        assertTrue(b64.length() > 0, "base64 应非空");
    }
}
