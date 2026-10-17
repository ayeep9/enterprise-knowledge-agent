package com.rag.gateway.feign;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

import java.util.Map;

/**
 * ============================================================================
 * P4-1 rag-service OpenFeign 客户端（服务名 rag-rag，经 Nacos 发现）
 * ----------------------------------------------------------------------------
 * 演示（Demo）：内部调用不校验 token；重试默认关闭（防高危副作用重复）。
 * 生产推荐（Prod）：内部 token + mTLS；超时分级（连接 2s / 读 5s）。
 */
@FeignClient(name = "rag-rag", path = "/internal")
public interface RagFeignClient {

    /** 远程混合检索。 */
    @PostMapping("/retrieve")
    Map<String, Object> retrieve(@RequestBody Map<String, Object> body);
}
