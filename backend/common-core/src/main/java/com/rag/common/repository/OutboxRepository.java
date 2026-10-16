package com.rag.common.repository;

import com.rag.common.entity.OutboxEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/**
 * 删除一致性发件箱 Repository（P3 项9：recycle_outbox 表）。
 */
public interface OutboxRepository extends JpaRepository<OutboxEntity, Long> {

    /**
     * 按文档查询发件箱记录（按 ID 倒序，最新操作在前；排查/演示用）。
     *
     * @param docId 文档 ID
     * @return 该文档的全部 outbox 记录
     */
    List<OutboxEntity> findByDocIdOrderByIdDesc(Long docId);

    /**
     * 生产补偿预留：查询全部 FAILED 记录（按创建时间升序，最老先补偿）。
     * 演示代码（Demo）：定时任务未自动重试，仅人工/日志排查用；
     * 生产推荐写法（Prod）：定时扫描此结果集，按 operation 补偿重试 + attempts 退避。
     *
     * @return FAILED 状态记录
     */
    List<OutboxEntity> findByStateOrderByCreatedAtAsc(String state);
}
