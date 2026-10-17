package com.rag.gateway.feign;

import com.rag.common.dto.response.DocDTO;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * P4-1 gateway→rag 文档域远程客户端（服务名 rag-rag，端口 18082）
 * ----------------------------------------------------------------------------
 * 覆盖：文档上传(base64 JSON)/列表/软删/回收站/恢复/彻底删。
 * 高危写（soft-delete/restore/purge）Feign 重试保持默认关闭，防重复副作用。
 * upload 用 base64 JSON 而非 multipart，规避 feign-form 额外依赖。
 */
@FeignClient(name = "rag-rag", path = "/internal/doc")
public interface RagDocFeignClient {

    /** 远程上传：body={ownerId,title,originalFilename,contentType,base64}。 */
    @PostMapping("/upload")
    DocDTO upload(@RequestBody Map<String, Object> body);

    /** 远程列表。 */
    @GetMapping("/list")
    List<DocDTO> list(@RequestParam("ownerId") String ownerId);

    /** 远程软删。 */
    @PostMapping("/{docId}/soft-delete")
    Map<String, Object> softDelete(@PathVariable("docId") Long docId,
                                   @RequestParam("userId") String userId);

    /** 远程回收站分页。 */
    @GetMapping("/recycle")
    Map<String, Object> recycle(@RequestParam("ownerId") String ownerId,
                                 @RequestParam("limit") int limit,
                                 @RequestParam("offset") int offset);

    /** 远程恢复。 */
    @PostMapping("/{docId}/restore")
    DocDTO restore(@PathVariable("docId") Long docId,
                   @RequestParam("userId") String userId);

    /** 远程彻底删。 */
    @PostMapping("/{docId}/purge")
    Map<String, Object> purge(@PathVariable("docId") Long docId,
                             @RequestParam("userId") String userId);
}
