package com.rag.kb.repository;

import com.rag.kb.entity.EvaluationTaskEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/**
 * 评估任务仓库（P23）。
 */
public interface EvaluationTaskRepository extends JpaRepository<EvaluationTaskEntity, Long> {

    /** 全部任务（平台管理员视图，任务数有限）。 */
    List<EvaluationTaskEntity> findAllByOrderByTaskIdDesc();

    /** 按空间的任务列表。 */
    List<EvaluationTaskEntity> findByKbIdOrderByTaskIdDesc(String kbId);

    /** 按空间 + 状态。 */
    List<EvaluationTaskEntity> findByKbIdAndStatusOrderByTaskIdDesc(String kbId, String status);

    /** 精确定位任务。 */
    Optional<EvaluationTaskEntity> findByTaskId(Long taskId);
}
