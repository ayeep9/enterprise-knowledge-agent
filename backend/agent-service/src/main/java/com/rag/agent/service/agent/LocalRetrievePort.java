package com.rag.agent.service.agent;

import com.rag.rag.retrieve.HybridChunk;
import com.rag.rag.retrieve.HybridRetriever;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * local 模式：直接进程内调用 HybridRetriever（聚合部署默认）。
 */
@Component
@ConditionalOnProperty(name = "rag.call-mode", havingValue = "local", matchIfMissing = true)
public class LocalRetrievePort implements RetrievePort {

    private final HybridRetriever retriever;

    public LocalRetrievePort(HybridRetriever retriever) {
        this.retriever = retriever;
    }

    @Override
    public List<HybridChunk> retrieve(String query, Set<Long> visibleDocIds) {
        return retriever.retrieve(query, visibleDocIds);
    }
}
