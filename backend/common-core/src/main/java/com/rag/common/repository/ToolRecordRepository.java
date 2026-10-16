package com.rag.common.repository;

import com.rag.common.entity.ToolRecordEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/**
 * 工具调用留痕 Repository（契约 §6 tool_records 表）。
 */
public interface ToolRecordRepository extends JpaRepository<ToolRecordEntity, Long> {

    /**
     * 按 traceId 查一次问答的全部工具调用（排查/回放用）。
     *
     * @param traceId 链路 ID
     * @return 工具调用记录列表
     */
    List<ToolRecordEntity> findByTraceIdOrderByCreatedAtAsc(String traceId);
}
