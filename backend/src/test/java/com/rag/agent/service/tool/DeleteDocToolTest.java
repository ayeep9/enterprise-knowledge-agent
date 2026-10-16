package com.rag.agent.service.tool;

import com.rag.agent.common.BizException;
import com.rag.agent.common.ErrorCode;
import com.rag.agent.service.doc.DocService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

/**
 * DeleteDocTool 单元测试（P3 项9：审批恢复后执行软删除，话术改为「已移入回收站」）。
 * 覆盖：执行委托 DocService.softDelete / 异常向上传播（由 HumanApprovalService 记坏例）
 * / finalAnswer 话术不再出现「已彻底删除」。
 */
class DeleteDocToolTest {

    /**
     * 执行委托到 DocService.softDelete，并携带 __userId；话术含「回收站」。
     */
    @Test
    void execute_delegatesToDocServiceSoftDelete() throws Exception {
        DocService docService = Mockito.mock(DocService.class);
        DeleteDocTool tool = new DeleteDocTool(docService);

        String out = tool.execute(Map.of("docId", 7L, "__userId", "alice"));

        verify(docService).softDelete(eq(7L), eq("alice"));
        assertTrue(out.contains("docId=7"), "话术应含 docId=7，实际: " + out);
        assertTrue(out.contains("回收站"), "话术应明确软删除语义（回收站），实际: " + out);
        assertTrue(!out.contains("已彻底删除"), "P3 项9：话术不得再用「已彻底删除」，实际: " + out);
    }

    /**
     * 底层软删除异常向上传播，由恢复执行入口记录坏例并收敛 FAILED。
     */
    @Test
    void execute_propagatesDeleteError() {
        DocService docService = Mockito.mock(DocService.class);
        doThrow(new BizException(ErrorCode.DOC_NOT_FOUND, "docId=999"))
                .when(docService).softDelete(eq(999L), eq("alice"));
        DeleteDocTool tool = new DeleteDocTool(docService);

        BizException ex = assertThrows(BizException.class,
                () -> tool.execute(Map.of("docId", 999L, "__userId", "alice")));
        assertTrue(ex.getMessage().contains("docId=999"));
    }
}
