package com.rag.agent.service.obs;

import com.rag.agent.config.ObsProperties;
import com.rag.agent.entity.BadCaseEntity;
import com.rag.agent.repository.BadCaseRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 * 坏例登记服务 BadCaseService（P3：规则触发 → bad_cases 表）
 * ----------------------------------------------------------------------------
 * 坏例规则（演示规则，硬编码触发点在 RagSubAgent / MainAgent / HumanApprovalService）：
 *   ZERO_HIT    —— 已授权知识库检索零命中（该拒答却没有拒答的风险点）
 *   TOOL_ERROR  —— 工具执行异常（天气 API 挂、删除失败等）
 *   LLM_ERROR   —— LLM 调用失败/超时
 *   OVERSCOPE   —— 越权/超范围请求（非管理员要求删除他人文档等）
 *
 * 演示代码（Demo）：规则与问题一一对应登记；
 * 生产推荐写法（Prod）：
 *   - 坏例去重（同问题 24h 合并计数），加人工标注字段（确认幻觉/误报）；
 *   - 与评测集联动：修复后的坏例自动进入回归评测集；
 *   - 点踩/点赞信号接入 IM 工单流。
 */
@Slf4j
@Service
public class BadCaseService {

    /** 坏例类型常量（与 bad_cases.type 列对齐） */
    public static final String ZERO_HIT = "ZERO_HIT";
    /** 坏例类型：工具执行异常 */
    public static final String TOOL_ERROR = "TOOL_ERROR";
    /** 坏例类型：LLM 调用失败 */
    public static final String LLM_ERROR = "LLM_ERROR";
    /** 坏例类型：越权/超范围 */
    public static final String OVERSCOPE = "OVERSCOPE";

    /** 坏例仓库 */
    private final BadCaseRepository repo;

    /** 可观测参数 */
    private final ObsProperties props;

    /** 指标聚合（坏例计数） */
    private final MetricsService metrics;

    /**
     * Spring 构造注入。
     *
     * @param repo    坏例仓库
     * @param props   可观测参数
     * @param metrics 指标聚合
     */
    public BadCaseService(BadCaseRepository repo, ObsProperties props, MetricsService metrics) {
        this.repo = repo;
        this.props = props;
        this.metrics = metrics;
    }

    /**
     * 检索零命中坏例。
     *
     * @param question 用户问题
     */
    public void recordZeroHit(String question) {
        if (!props.isBadcaseZeroHit()) {
            return;
        }
        save(question, ZERO_HIT, "已授权知识库混合检索零命中，需要人工确认是否应补充文档或改写问题");
    }

    /**
     * 工具执行异常坏例。
     *
     * @param question 用户问题（可为空）
     * @param detail   异常详情
     */
    public void recordToolError(String question, String detail) {
        if (!props.isBadcaseToolError()) {
            return;
        }
        save(question == null ? "" : question, TOOL_ERROR, truncate(detail));
    }

    /**
     * LLM 调用失败坏例。
     *
     * @param question 用户问题
     * @param detail   异常详情
     */
    public void recordLlmError(String question, String detail) {
        save(question == null ? "" : question, LLM_ERROR, truncate(detail));
    }

    /**
     * 越权/超范围坏例。
     *
     * @param question 用户问题
     * @param detail   详情
     */
    public void recordOverScope(String question, String detail) {
        save(question == null ? "" : question, OVERSCOPE, truncate(detail));
    }

    /**
     * 落库一行坏例并同步指标计数。
     *
     * @param question 问题
     * @param type     类型
     * @param detail   详情
     */
    private void save(String question, String type, String detail) {
        try {
            BadCaseEntity e = new BadCaseEntity();
            e.setQuestion(truncate(question == null ? "" : question));
            e.setType(type);
            e.setDetail(detail);
            e.setCreatedAt(LocalDateTime.now());
            repo.save(e);
            metrics.recordBadCase();
            log.info("[BadCaseService] 登记坏例 type={}, question={}", type, truncate(question));
        } catch (Exception ex) {
            // 演示代码：坏例登记失败不影响主链路
            log.warn("[BadCaseService] 登记失败 type={}: {}", type, ex.getMessage());
        }
    }

    /**
     * 最近 N 条坏例（GET /api/badcases?limit=20 数据源）。
     *
     * @param limit 条数上限
     * @return 坏例实体列表
     */
    public List<BadCaseEntity> list(int limit) {
        try {
            return repo.findAllByOrderByCreatedAtDesc(PageRequest.of(0, Math.max(1, limit)));
        } catch (Exception e) {
            log.warn("[BadCaseService] 查询失败: {}", e.getMessage());
            return new ArrayList<>();
        }
    }

    /**
     * 问题列截断（VARCHAR(1024) 保护）。
     *
     * @param s 原文
     * @return 截断后文本
     */
    private String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() > 1000 ? s.substring(0, 1000) + "…" : s;
    }
}
