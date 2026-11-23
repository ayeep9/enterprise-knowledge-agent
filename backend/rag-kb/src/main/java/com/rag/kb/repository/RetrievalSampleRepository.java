package com.rag.kb.repository;

import com.rag.kb.entity.RetrievalSampleEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

/**
 * 检索样本仓库（P23）。
 */
public interface RetrievalSampleRepository extends JpaRepository<RetrievalSampleEntity, Long> {

    /** 单空间已采样总数（上限判定）。 */
    long countByKbId(String kbId);

    /** 单任务样本分页。 */
    Page<RetrievalSampleEntity> findByTaskId(Long taskId, Pageable pageable);

    /** 单任务 + 版本过滤分页（A/B 报表钻取）。 */
    Page<RetrievalSampleEntity> findByTaskIdAndVersion(Long taskId, String version, Pageable pageable);

    /** 单任务全部样本（报表/导出，受调用方行数上限约束）。 */
    List<RetrievalSampleEntity> findByTaskIdOrderBySampleIdAsc(Long taskId);

    /** 单任务样本数。 */
    long countByTaskId(Long taskId);

    /** 未绑定任务的样本（创建任务时回填）。 */
    List<RetrievalSampleEntity> findByKbIdAndTaskIdIsNullOrderBySampleIdDesc(String kbId, Pageable pageable);

    /** 单空间样本（报表，按时间升序；受调用方行数上限约束）。 */
    List<RetrievalSampleEntity> findByKbIdOrderBySampleIdAsc(String kbId);

    /** 单空间 + 实验样本（A/B 报表）。 */
    List<RetrievalSampleEntity> findByKbIdAndExpIdOrderBySampleIdAsc(String kbId, String expId);

    /** 按样本 ID 批量取（打分聚合）。 */
    List<RetrievalSampleEntity> findBySampleIdIn(Collection<Long> sampleIds);

    /** 把未绑定样本批量绑定到任务。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("update RetrievalSampleEntity s set s.taskId = :taskId where s.sampleId in :ids and s.taskId is null")
    int bindTask(@Param("taskId") Long taskId, @Param("ids") Collection<Long> ids);
}
