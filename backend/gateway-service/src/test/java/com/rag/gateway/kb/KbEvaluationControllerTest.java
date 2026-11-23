package com.rag.gateway.kb;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.GlobalExceptionHandler;
import com.rag.common.context.UserContext;
import com.rag.kb.config.EvaluationProperties;
import com.rag.kb.evaluation.sample.RetrievalSampleSampler;
import com.rag.kb.evaluation.sample.SampleQueueDispatcher;
import com.rag.kb.evaluation.service.RetrievalEvaluationService;
import com.rag.kb.pipeline.KbAccessDeniedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 评估管理接口单测（P23 门禁⑤：READER 1003、ADMIN 导出、开关 503）。
 */
class KbEvaluationControllerTest {

    private RetrievalEvaluationService service;

    private EvaluationProperties properties;

    private RetrievalSampleSampler sampler;

    private SampleQueueDispatcher dispatcher;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        service = Mockito.mock(RetrievalEvaluationService.class);
        properties = new EvaluationProperties();
        properties.setEnabled(true);
        sampler = Mockito.mock(RetrievalSampleSampler.class);
        dispatcher = Mockito.mock(SampleQueueDispatcher.class);
        mockMvc = MockMvcBuilders.standaloneSetup(
                        new KbEvaluationController(service, properties, sampler, dispatcher))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        UserContext.set("alice");
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void createReturns503WhenDisabled() throws Exception {
        properties.setEnabled(false);
        mockMvc.perform(post("/api/kb/evaluation/task/create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"taskName\":\"任务A\",\"kbId\":\"kb-a\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value(9999));
        verify(service, never()).createTask(anyString(), anyString(), anyString(), any(), any(), any());
    }

    @Test
    void createDelegatesToService() throws Exception {
        when(service.createTask(eq("alice"), eq("任务A"), eq("kb-a"), eq("exp1"), eq(50), isNull()))
                .thenReturn(Map.of("taskId", 7L, "status", "ACTIVE", "boundSamples", 2));

        mockMvc.perform(post("/api/kb/evaluation/task/create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"taskName\":\"任务A\",\"kbId\":\"kb-a\",\"expId\":\"exp1\",\"sampleLimit\":50}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.taskId").value(7))
                .andExpect(jsonPath("$.data.boundSamples").value(2));
    }

    @Test
    void statusExposesSwitchesAndQueue() throws Exception {
        when(service.status(eq("alice"), any(), any())).thenReturn(Map.of(
                "enabled", true, "sampleRate", 0.5, "queueSize", 512,
                "submitted", 3L, "dropped", 0L, "written", 3L, "failed", 0L));
        when(dispatcher.depth()).thenReturn(0);

        mockMvc.perform(get("/api/kb/evaluation/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.sampleRate").value(0.5));
    }

    @Test
    void readerSubmitIsRejectedWith1003() throws Exception {
        when(service.submitScore(eq("alice"), anyLong(), anyInt(), anyInt(), anyInt(), any(), any(), any()))
                .thenThrow(new BizException(ErrorCode.FORBIDDEN, "需要 EDITOR，当前 READER"));

        mockMvc.perform(post("/api/kb/evaluation/ticket/submit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sampleId\":11,\"recallScore\":5,\"precisionScore\":5,\"usefulnessScore\":5}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(1003))
                .andExpect(jsonPath("$.message", org.hamcrest.Matchers.containsString("需要 EDITOR")));
    }

    @Test
    void readerRbacDeniedIsMappedTo1003Not403() throws Exception {
        when(service.submitScore(eq("alice"), anyLong(), anyInt(), anyInt(), anyInt(), any(), any(), any()))
                .thenThrow(new KbAccessDeniedException("角色权限不足：需要 EDITOR，当前 READER"));

        mockMvc.perform(post("/api/kb/evaluation/ticket/submit")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sampleId\":11,\"recallScore\":5,\"precisionScore\":5,\"usefulnessScore\":5}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(1003))
                .andExpect(jsonPath("$.message", org.hamcrest.Matchers.containsString("需要 EDITOR")));
    }

    @Test
    void exportStreamsCsvAttachmentWithBom() throws Exception {
        when(service.exportCsv("alice", 7L)).thenReturn("sampleId,kbId\n11,kb-a\n");
        when(service.csvBytes(anyString())).thenCallRealMethod();

        byte[] body = mockMvc.perform(get("/api/kb/evaluation/export").param("taskId", "7"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition",
                        "attachment; filename=\"evaluation-task-7.csv\""))
                .andExpect(content().contentTypeCompatibleWith("text/csv"))
                .andReturn().getResponse().getContentAsByteArray();

        org.junit.jupiter.api.Assertions.assertEquals((byte) 0xEF, body[0]);
        org.junit.jupiter.api.Assertions.assertEquals((byte) 0xBB, body[1]);
        org.junit.jupiter.api.Assertions.assertEquals((byte) 0xBF, body[2]);
    }

    @Test
    void samplesPassesPagingParameters() throws Exception {
        when(service.samples("alice", 7L, "variant-A", 1, 5)).thenReturn(Map.of(
                "total", 6, "page", 1, "size", 5, "items", List.of()));

        mockMvc.perform(get("/api/kb/evaluation/task/samples")
                        .param("taskId", "7").param("version", "variant-A")
                        .param("page", "1").param("size", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(6))
                .andExpect(jsonPath("$.data.page").value(1));
    }
}
