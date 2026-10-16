package com.rag.agent.controller;

import com.rag.agent.common.ApiResponse;
import com.rag.agent.dto.response.BadCaseDTO;
import com.rag.agent.service.obs.BadCaseService;
import com.rag.agent.service.obs.MetricsService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * ============================================================================
 * 可观测控制器（契约 §6：/api/badcases、/api/observability/metrics）
 * ----------------------------------------------------------------------------
 * 演示代码（Demo）：指标内存聚合直接返回；
 * 生产推荐写法（Prod）：指标改 Redis/ClickHouse 持久化并按时间窗口查询，
 *   badcases 加分页与人工标注筛选。
 */
@Slf4j
@RestController
@RequestMapping("/api")
public class ObservabilityController {

    /** 坏例服务 */
    private final BadCaseService badCaseService;

    /** 指标服务 */
    private final MetricsService metricsService;

    /**
     * Spring 构造注入。
     *
     * @param badCaseService 坏例服务
     * @param metricsService 指标服务
     */
    public ObservabilityController(BadCaseService badCaseService, MetricsService metricsService) {
        this.badCaseService = badCaseService;
        this.metricsService = metricsService;
    }

    /**
     * 最近坏例列表。
     *
     * @param limit 条数上限（默认 20）
     * @return 坏例列表
     */
    @GetMapping("/badcases")
    public ApiResponse<List<BadCaseDTO>> badCases(@RequestParam(defaultValue = "20") int limit) {
        List<BadCaseDTO> list = badCaseService.list(limit).stream()
                .map(BadCaseDTO::from).toList();
        return ApiResponse.ok(list);
    }

    /**
     * 聚合指标（契约字段逐字对齐）。
     *
     * @return {totalRequests, avgLatencyMs, totalPromptTokens, totalCompletionTokens,
     *          toolCallCount, badCaseCount}
     */
    @GetMapping("/observability/metrics")
    public ApiResponse<MetricsService.MetricsSnapshot> metrics() {
        return ApiResponse.ok(metricsService.snapshot());
    }
}
