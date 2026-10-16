package com.rag.agent.service.obs;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.agent.config.ObsProperties;
import com.rag.agent.entity.ToolRecordEntity;
import com.rag.agent.repository.ToolRecordRepository;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

/**
 * ============================================================================
 * 工具调用留痕记录器 TokenUsageRecorder（P3：写 tool_records 表）
 * ----------------------------------------------------------------------------
 * 职责：
 *   Agent 每执行一次工具（检索/天气/高危删除）落一行审计：
 *   traceId / sessionId / toolName / input / output / latencyMs（契约 §6）。
 *
 * traceId 优先级：显式入参 > MDC（TraceFilter 放入），保证审批恢复等
 *   非 HTTP 线程内的调用也能取到任务级 traceId。
 *
 * 演示代码（Demo）：同步落库，input/output 截断到 maxRecordChars；
 * 生产推荐写法（Prod）：
 *   - 写库改异步队列（kafka/RocketMQ），工具主链路不等 DB；
 *   - 大文本 output 只存摘要+对象存储指针；敏感参数脱敏。
 */
@Slf4j
@Service
public class TokenUsageRecorder {

    /** 工具留痕仓库 */
    private final ToolRecordRepository repo;

    /** 可观测参数 */
    private final ObsProperties props;

    /** JSON 序列化（input 参数 Map → 文本） */
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Spring 构造注入。
     *
     * @param repo  工具留痕仓库
     * @param props 可观测参数
     */
    public TokenUsageRecorder(ToolRecordRepository repo, ObsProperties props) {
        this.repo = repo;
        this.props = props;
    }

    /**
     * 记录一次工具调用。
     *
     * @param traceId   链路 ID（可空，空则取 MDC）
     * @param sessionId 会话 ID（可空）
     * @param toolName  工具名
     * @param input     入参对象（自动转 JSON）
     * @param output    出参文本（自动截断）
     * @param latencyMs 耗时（毫秒）
     */
    public void record(String traceId, Long sessionId, String toolName,
                       Object input, String output, long latencyMs) {
        if (!props.isEnabled()) {
            return;
        }
        try {
            String tid = (traceId == null || traceId.isBlank()) ? MDC.get("traceId") : traceId;
            ToolRecordEntity e = new ToolRecordEntity();
            e.setTraceId(tid == null ? "unknown" : tid);
            e.setSessionId(sessionId);
            e.setToolName(toolName);
            // 列声明 NOT NULL（MEDIUMTEXT），空值兜底为空串
            e.setInput(truncate(toJson(input)) == null ? "" : truncate(toJson(input)));
            e.setOutput(truncate(output) == null ? "" : truncate(output));
            e.setLatencyMs(Math.max(0, latencyMs));
            e.setCreatedAt(LocalDateTime.now());
            repo.save(e);
        } catch (Exception ex) {
            // 演示代码：留痕失败不阻断业务主链路（可观测不能反过来搞挂问答）
            log.warn("[TokenUsageRecorder] 留痕失败 tool={}: {}", toolName, ex.getMessage());
        }
    }

    /**
     * 对象转 JSON（失败转 toString）。
     *
     * @param obj 入参对象
     * @return JSON 文本
     */
    private String toJson(Object obj) {
        if (obj == null) {
            return null;
        }
        try {
            return mapper.writeValueAsString(obj);
        } catch (Exception e) {
            return String.valueOf(obj);
        }
    }

    /**
     * 按配置长度截断（防止 TEXT 列超长）。
     *
     * @param s 原文
     * @return 截断后文本
     */
    private String truncate(String s) {
        if (s == null) {
            return null;
        }
        int max = props.getMaxRecordChars();
        return s.length() <= max ? s : s.substring(0, max) + "…[truncated]";
    }
}
