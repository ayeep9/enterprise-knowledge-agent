package com.rag.gateway.doc;

import com.rag.common.dto.response.DocDTO;
import com.rag.common.dto.response.RecycleDTO;
import com.rag.gateway.feign.RagDocFeignClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * openfeign 模式：gateway → rag-rag(18082) /internal/doc/* 远程文档操作。
 * upload 读字节 → base64 JSON 转发；recycle 解析 {records,total}。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "rag.call-mode", havingValue = "openfeign")
public class RemoteDocOpsPort implements DocOpsPort {

    private final RagDocFeignClient feign;

    public RemoteDocOpsPort(RagDocFeignClient feign) {
        this.feign = feign;
    }

    @Override
    public DocDTO upload(MultipartFile file, String title, String ownerId) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ownerId", ownerId);
            body.put("title", title);
            body.put("originalFilename", file.getOriginalFilename());
            body.put("contentType", file.getContentType() == null ? "text/plain" : file.getContentType());
            body.put("base64", Base64.getEncoder().encodeToString(file.getBytes()));
            log.info("[RemoteDocOpsPort] gateway→rag-rag /internal/doc/upload owner={}", ownerId);
            return feign.upload(body);
        } catch (Exception e) {
            throw new RuntimeException("远程上传失败: " + e.getMessage(), e);
        }
    }

    @Override
    public List<DocDTO> list(String ownerId) {
        return feign.list(ownerId);
    }

    @Override
    public void softDelete(Long docId, String userId) {
        log.info("[RemoteDocOpsPort] gateway→rag-rag /internal/doc/{}/soft-delete", docId);
        feign.softDelete(docId, userId);
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<RecycleDTO> listRecycle(String ownerId, int limit, int offset) {
        Map<String, Object> resp = feign.recycle(ownerId, limit, offset);
        return (List<RecycleDTO>) resp.get("records");
    }

    @Override
    public long countRecycle(String ownerId) {
        Map<String, Object> resp = feign.recycle(ownerId, 1, 0);
        Object total = resp.get("total");
        return total == null ? 0 : ((Number) total).longValue();
    }

    @Override
    public DocDTO restore(Long docId, String userId) {
        log.info("[RemoteDocOpsPort] gateway→rag-rag /internal/doc/{}/restore", docId);
        return feign.restore(docId, userId);
    }

    @Override
    public void purge(Long docId, String userId) {
        log.info("[RemoteDocOpsPort] gateway→rag-rag /internal/doc/{}/purge", docId);
        feign.purge(docId, userId);
    }
}
