package com.rag.common.repository;

import com.rag.common.entity.ModelRouteEventEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * ============================================================================
 * 模型路由审计仓库 ModelRouteEventRepository（P28）
 * ============================================================================
 */
@Repository
public interface ModelRouteEventRepository extends JpaRepository<ModelRouteEventEntity, Long> {

    /**
     * 最近 N 条事件（运维排查用）。
     *
     * @return 倒序事件列表
     */
    List<ModelRouteEventEntity> findTop50ByOrderByIdDesc();

    /**
     * 按引擎+模型查最近事件。
     *
     * @param engineMode 引擎
     * @param modelId    模型
     * @return 倒序事件列表
     */
    List<ModelRouteEventEntity> findTop20ByEngineModeAndModelIdOrderByIdDesc(String engineMode, String modelId);
}
