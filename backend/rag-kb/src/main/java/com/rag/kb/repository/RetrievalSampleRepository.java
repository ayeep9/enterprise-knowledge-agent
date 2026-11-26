package com.rag.kb.repository;

import com.rag.kb.entity.RetrievalSampleEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

/**
 * 检索样本仓库（P23）。
 */
public interface RetrievalSampleRepository
        extends JpaRepository<RetrievalSampleEntity, Long>, JpaSpecificationExecutor<RetrievalSampleEntity> {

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

    /** P24：单空间某来源样本数（反馈回流上限/统计）。 */
    long countByKbIdAndSource(String kbId, String source);

    /** P24：单空间某来源自某时刻起样本数（日上限判定）。 */
    long countByKbIdAndSourceAndCreatedAtGreaterThanEqual(String kbId, String source, LocalDateTime since);

    /** P25：时间窗内样本（诊断聚合，按 sampleId 升序；调用方自行截断）。 */
    List<RetrievalSampleEntity> findByCreatedAtGreaterThanEqualOrderBySampleIdAsc(LocalDateTime from);

    /** P25：时间窗内单空间样本。 */
    List<RetrievalSampleEntity> findByKbIdAndCreatedAtGreaterThanEqualOrderBySampleIdAsc(String kbId, LocalDateTime from);

    /** P24：某来源全局样本数（待回流/汇总统计）。 */
    long countBySource(String source);

    /** P29：时间窗内单空间样本，按样本 ID 升序（挖掘主查询）。 */
    List<RetrievalSampleEntity> findByKbIdAndCreatedAtBetweenOrderBySampleIdAsc(String kbId, LocalDateTime from,
                                                                                LocalDateTime to);

    /** P29：已挖出难例的样本（报表/导出回查）。 */
    List<RetrievalSampleEntity> findByKbIdAndMiningLevelIsNotNullOrderBySampleIdAsc(String kbId);

    /** P29：某导出批次的样本（CSV 清单回查）。 */
    List<RetrievalSampleEntity> findByExportBatchIdOrderBySampleIdAsc(String exportBatchId);

    /** P29：全部有样本的空间（定时批量挖掘）。 */
    @Query("select distinct s.kbId from RetrievalSampleEntity s where s.kbId is not null")
    List<String> findDistinctKbIds();

    /** 把未绑定样本批量绑定到任务。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("update RetrievalSampleEntity s set s.taskId = :taskId where s.sampleId in :ids and s.taskId is null")
    int bindTask(@Param("taskId") Long taskId, @Param("ids") Collection<Long> ids);
}
