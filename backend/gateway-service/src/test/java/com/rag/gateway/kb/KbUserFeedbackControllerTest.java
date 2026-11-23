package com.rag.gateway.kb;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.common.context.UserContext;
import com.rag.kb.feedback.UserFeedbackService;
import com.rag.kb.feedback.model.FeedbackSubmitRequest;
import com.rag.kb.pipeline.KbAccessDeniedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 反馈接口（P24 交付物 5）：提交/列表/统计、越权 1003 映射。
 */
class KbUserFeedbackControllerTest {

    private UserFeedbackService service;

    private MockMvc mvc;

    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        service = mock(UserFeedbackService.class);
        mvc = MockMvcBuilders.standaloneSetup(new KbUserFeedbackController(service))
                .setControllerAdvice(new com.rag.common.GlobalExceptionHandler())
                .build();
        UserContext.set("alice");
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void submit_returnsAccepted() throws Exception {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("accepted", true);
        data.put("reflow", "queued");
        when(service.submit(eq("alice"), any())).thenReturn(data);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("kbId", "kb-alice");
        body.put("query", "请假的流程是什么？");
        body.put("feedbackType", "HALLUCINATION");
        body.put("sessionId", 1);
        body.put("messageId", "msg-1");
        mvc.perform(post("/api/kb/feedback/submit").contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.reflow").value("queued"));
    }

    @Test
    void submit_invalidType_mapsToFeedbackInvalid() throws Exception {
        // FeedbackTypeEnum.from 对非法值返回 null，服务层统一抛 2019
        when(service.submit(eq("alice"), any()))
                .thenThrow(new com.rag.common.BizException(com.rag.common.ErrorCode.FEEDBACK_INVALID,
                        "feedbackType 非法"));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("kbId", "kb-alice");
        body.put("feedbackType", "NOT_A_TYPE");
        mvc.perform(post("/api/kb/feedback/submit").contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(2019));
    }

    @Test
    void list_denied_returns1003() throws Exception {
        when(service.list(eq("alice"), eq("kb-alice"), any(), any(), anyInt(), anyInt()))
                .thenThrow(new KbAccessDeniedException("查看空间反馈汇总需要空间 ADMIN/OWNER 或平台管理员权限"));
        mvc.perform(get("/api/kb/feedback/list").param("kbId", "kb-alice"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(1003));
    }

    @Test
    void backlog_returnsCounts() throws Exception {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("totalReflowed", 3);
        when(service.backlog("alice", "kb-alice")).thenReturn(data);
        mvc.perform(get("/api/kb/feedback/sample-backlog").param("kbId", "kb-alice"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.totalReflowed").value(3));
    }

    @Test
    void status_exposesSwitches() throws Exception {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("enabled", true);
        data.put("reflowEnabled", false);
        when(service.status("alice")).thenReturn(data);
        mvc.perform(get("/api/kb/feedback/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reflowEnabled").value(false));
    }

    @Test
    void request_toFeedback_keepsMetadata() {
        FeedbackSubmitRequest req = new FeedbackSubmitRequest(12L, "msg-9", "kb-alice", "q",
                "DOC_ERROR", "备注", "trace-9", "exp1", "variant-A", "sig", "esig", "MISS", 33,
                List.of());
        var feedback = req.toFeedback();
        org.junit.jupiter.api.Assertions.assertEquals("kb-alice", feedback.kbId());
        org.junit.jupiter.api.Assertions.assertEquals(12L, feedback.sessionId());
        org.junit.jupiter.api.Assertions.assertEquals("DOC_ERROR", feedback.type().name());
        org.junit.jupiter.api.Assertions.assertTrue(feedback.negative());
    }
}
