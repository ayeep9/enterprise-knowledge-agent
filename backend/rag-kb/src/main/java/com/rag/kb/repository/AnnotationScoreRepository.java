package com.rag.kb.repository;

import com.rag.kb.entity.AnnotationScoreEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 标注打分明细仓库（P23）。
 */
public interface AnnotationScoreRepository extends JpaRepository<AnnotationScoreEntity, Long> {

    /** 单样本全部打分（多人均值）。 */
    List<AnnotationScoreEntity> findBySampleIdOrderByScoreIdAsc(Long sampleId);

    /** 样本 × 标注人（重复提交覆盖）。 */
    Optional<AnnotationScoreEntity> findBySampleIdAndAnnotator(Long sampleId, String annotator);

    /** 批量取打分（报表聚合）。 */
    List<AnnotationScoreEntity> findBySampleIdInOrderBySampleIdAsc(Collection<Long> sampleIds);

    /** 单样本打分人数。 */
    long countBySampleId(Long sampleId);
}
