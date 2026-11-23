package com.rag.kb.repository;

import com.rag.kb.entity.AnnotationTicketEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 标注工单仓库（P23）。
 */
public interface AnnotationTicketRepository extends JpaRepository<AnnotationTicketEntity, Long> {

    /** 任务下全部工单。 */
    List<AnnotationTicketEntity> findByTaskIdOrderByTicketIdDesc(Long taskId);

    /** 样本 × 标注人（幂等分配）。 */
    Optional<AnnotationTicketEntity> findBySampleIdAndAssignee(Long sampleId, String assignee);

    /** 某标注人的待办工单。 */
    List<AnnotationTicketEntity> findByAssigneeAndStatusOrderByTicketIdAsc(String assignee, String status);

    /** 样本已分配的工单（统计）。 */
    List<AnnotationTicketEntity> findBySampleIdIn(Collection<Long> sampleIds);

    /** 任务下工单数。 */
    long countByTaskId(Long taskId);

    /** 任务下某状态工单数（进度）。 */
    long countByTaskIdAndStatus(Long taskId, String status);
}
