package com.rag.agent.feign;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

import java.util.Map;

/**
 * ============================================================================
 * P4-1 agent→rag 远程检索客户端（服务名 rag-rag，经 Nacos 发现）
 * ----------------------------------------------------------------------------
 * 调用方：RagSubAgent（rag.call-mode=openfeign 时）。
 * 重试：Feign 默认 NEVER_RETRY（高危写才需要关重试；retrieve 只读，保持默认即可）。
 * 内部鉴权：由 InternalTokenRequestInterceptor 统一注入 X-Internal-Token。
 */
@FeignClient(name = "rag-rag", path = "/internal")
public interface RagRetrieveFeignClient {

    /** 远程混合检索：返回 {hitCount, chunks:[{docId,chunkIndex,title,content}]}。 */
    @PostMapping("/retrieve")
    Map<String, Object> retrieve(@RequestBody Map<String, Object> body);
}
