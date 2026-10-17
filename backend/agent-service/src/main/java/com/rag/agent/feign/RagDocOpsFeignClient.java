package com.rag.agent.feign;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.Map;

/**
 * ============================================================================
 * P4-2 agent→rag 远程文档软删客户端（服务名 rag-rag，经 Nacos 发现）
 * ----------------------------------------------------------------------------
 * 用途：Seata 全局事务演示中，agent(TM) 通过它触发 rag(RM) 的 documents 软删分支，
 *   XID 由 InternalTokenRequestInterceptor 自动透传。
 * 重试：高危写保持 NEVER_RETRY，不重复触发副作用。
 */
@FeignClient(name = "rag-rag", path = "/internal")
public interface RagDocOpsFeignClient {

    /** 远程软删文档：rag 侧置 documents.deleted_at + 删 Milvus/BM25 切片。 */
    @PostMapping("/doc/{docId}/soft-delete")
    Map<String, Object> softDelete(@PathVariable("docId") Long docId,
                                  @RequestParam("userId") String userId);

    /** P4-2 Seata 演示：单表 UPDATE deleted_at（无 outbox 旁路，AT 回滚干净）。 */
    @PostMapping("/seata/mark-deleted")
    Map<String, Object> markDeleted(@RequestParam("docId") Long docId);
}
