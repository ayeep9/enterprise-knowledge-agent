package com.rag.kb.repository;

import com.rag.kb.entity.AlarmTicketEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 告警工单仓库（P25）。
 */
public interface AlarmTicketRepository extends JpaRepository<AlarmTicketEntity, Long> {

    /** 空间分页（全部状态）。 */
    Page<AlarmTicketEntity> findBySpaceId(String spaceId, Pageable pageable);

    /** 空间 + 状态分页。 */
    Page<AlarmTicketEntity> findBySpaceIdAndStatus(String spaceId, String status, Pageable pageable);

    /** 空间 + 根因分页。 */
    Page<AlarmTicketEntity> findBySpaceIdAndRootCauseType(String spaceId, String rootCauseType, Pageable pageable);

    /** 空间 + 状态 + 根因分页。 */
    Page<AlarmTicketEntity> findBySpaceIdAndStatusAndRootCauseType(String spaceId, String status,
                                                                   String rootCauseType, Pageable pageable);

    /** 全局状态分页（平台管理员）。 */
    Page<AlarmTicketEntity> findByStatus(String status, Pageable pageable);

    /** 计数。 */
    long countByStatus(String status);

    /** 空间 + 状态计数。 */
    long countBySpaceIdAndStatus(String spaceId, String status);

    /** 去噪：窗口内同空间同根因的 OPEN 工单。 */
    Optional<AlarmTicketEntity> findFirstBySpaceIdAndRootCauseTypeAndStatusAndCreateTimeAfterOrderByCreateTimeDesc(
            @Param("spaceId") String spaceId, @Param("rootCauseType") String rootCauseType,
            @Param("status") String status, @Param("after") LocalDateTime after);

    /** 去噪（含规则）：窗口内同空间同根因同规则的 OPEN 工单（P25 口径：同空间同根因但不同规则各开一单）。 */
    Optional<AlarmTicketEntity> findFirstBySpaceIdAndRootCauseTypeAndTriggerRuleAndStatusAndCreateTimeAfterOrderByCreateTimeDesc(
            @Param("spaceId") String spaceId, @Param("rootCauseType") String rootCauseType,
            @Param("triggerRule") String triggerRule, @Param("status") String status,
            @Param("after") LocalDateTime after);

    /** 静默判定：同空间同根因、SILENCED 且静默未过期。 */
    Optional<AlarmTicketEntity> findFirstBySpaceIdAndRootCauseTypeAndStatusAndSilenceUntilAfterOrderBySilenceUntilDesc(
            @Param("spaceId") String spaceId, @Param("rootCauseType") String rootCauseType,
            @Param("status") String status, @Param("now") LocalDateTime now);

    /** 导出/汇总用：空间全量（受限行数）。 */
    List<AlarmTicketEntity> findBySpaceIdOrderByTicketIdDesc(String spaceId, Pageable pageable);
}
