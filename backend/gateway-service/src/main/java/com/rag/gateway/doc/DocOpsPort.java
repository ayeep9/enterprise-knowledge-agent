package com.rag.gateway.doc;

import com.rag.common.dto.response.DocDTO;
import com.rag.common.dto.response.RecycleDTO;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/**
 * ============================================================================
 * P4-1 gateway 文档域调用端口（rag.call-mode 切换点）
 * ----------------------------------------------------------------------------
 * local    ：进程内直调 DocService（聚合部署）。
 * openfeign：经 Nacos 发现 rag-rag，调 /internal/doc/* 远程文档操作（18082）。
 * upload 经 base64 JSON 转发（规避 multipart-over-feign）。
 */
public interface DocOpsPort {

    DocDTO upload(MultipartFile file, String title, String ownerId);

    List<DocDTO> list(String ownerId);

    void softDelete(Long docId, String userId);

    List<RecycleDTO> listRecycle(String ownerId, int limit, int offset);

    long countRecycle(String ownerId);

    DocDTO restore(Long docId, String userId);

    void purge(Long docId, String userId);
}
