package com.rag.gateway.doc;

import com.rag.common.dto.response.DocDTO;
import com.rag.common.dto.response.RecycleDTO;
import com.rag.rag.doc.DocService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/** local 模式：进程内直调 DocService（聚合部署默认）。 */
@Component
@ConditionalOnProperty(name = "rag.call-mode", havingValue = "local", matchIfMissing = true)
public class LocalDocOpsPort implements DocOpsPort {

    private final DocService docService;

    public LocalDocOpsPort(DocService docService) {
        this.docService = docService;
    }

    @Override
    public DocDTO upload(MultipartFile file, String title, String ownerId) {
        return docService.upload(file, title, ownerId);
    }

    @Override
    public List<DocDTO> list(String ownerId) {
        return docService.list(ownerId);
    }

    @Override
    public void softDelete(Long docId, String userId) {
        docService.softDelete(docId, userId);
    }

    @Override
    public List<RecycleDTO> listRecycle(String ownerId, int limit, int offset) {
        return docService.listRecycle(ownerId, limit, offset);
    }

    @Override
    public long countRecycle(String ownerId) {
        return docService.countRecycle(ownerId);
    }

    @Override
    public DocDTO restore(Long docId, String userId) {
        return docService.restore(docId, userId);
    }

    @Override
    public void purge(Long docId, String userId) {
        docService.purge(docId, userId);
    }
}
