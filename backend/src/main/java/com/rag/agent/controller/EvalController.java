package com.rag.agent.controller;

import com.rag.agent.common.ApiResponse;
import com.rag.agent.dto.request.EvalRunRequest;
import com.rag.agent.service.eval.EvalService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * ============================================================================
 * 评测控制器（契约 §6：POST /api/eval/run）
 * ----------------------------------------------------------------------------
 * 演示代码（Demo）：同步跑完 demo.json 全部用例（实跑 LLM/检索，耗时较长）；
 * 生产推荐写法（Prod）：评测异步执行，任务 ID 轮询结果，黄金集 CI 化。
 */
@Slf4j
@RestController
@RequestMapping("/api/eval")
public class EvalController {

    /** 评测服务 */
    private final EvalService evalService;

    /**
     * Spring 构造注入。
     *
     * @param evalService 评测服务
     */
    public EvalController(EvalService evalService) {
        this.evalService = evalService;
    }

    /**
     * 运行评测集。
     *
     * @param req {testSet:"demo"}
     * @return {metrics:{recallAtK,precisionAtK,mrr,hallucinationRate}, cases:[{question,hit,reason}]}
     */
    @PostMapping("/run")
    public ApiResponse<EvalService.EvalResult> run(@RequestBody(required = false) EvalRunRequest req) {
        String testSet = (req == null || req.getTestSet() == null || req.getTestSet().isBlank())
                ? "demo" : req.getTestSet();
        return ApiResponse.ok(evalService.run(testSet));
    }
}
