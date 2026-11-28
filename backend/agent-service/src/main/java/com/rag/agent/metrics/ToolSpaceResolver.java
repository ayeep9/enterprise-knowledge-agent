package com.rag.agent.metrics;

import com.rag.common.entity.DocEntity;
import com.rag.common.repository.DocumentRepository;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * ============================================================================
 * 工具调用空间解析 ToolSpaceResolver（P31 / D新-2）
 * ----------------------------------------------------------------------------
 * 背景：P30 的 space 标签只从工具入参里取 spaceId/kbId，而知识库工具实际只
 * 暴露 docId（例如 DocumentMetaTool），于是线上 tag 全是 unknown，Grafana
 * 按空间筛选失效。
 *
 * 解析顺序（命中即返回）：
 *   1. 入参显式字段 spaceId / space / kbId / kb_id / __spaceId；
 *   2. 请求级 MDC（网关 X-Kb-Id / 内部流转写入的 kbId、spaceId）；
 *   3. 入参 docId → documents.kb_id；
 *   4. 隐藏上下文 __visibleDocIds：全部落在同一 kb 时取该 kb，多空间不猜；
 *   5. 仍取不到 → unknown（保持原有兜底语义，不阻断打点）。
 *
 * 之所以放在 agent-service：DocumentRepository 在这个模块可用，
 * toolkit 只负责把入参透传出来，不做业务反查。
 * ============================================================================
 */
@Component
public class ToolSpaceResolver {

    /** 请求级空间 MDC key（与网关 X-Kb-Id 对齐）。 */
    public static final String MDC_KB = "kbId";

    /** 入参里可能承载空间的字段，按优先级排列。 */
    private static final String[] ARG_KEYS = {"spaceId", "space", "__spaceId", "kbId", "kb_id"};

    /** 兜底值：无空间上下文。 */
    public static final String UNKNOWN = "unknown";

    private final ObjectProvider<DocumentRepository> documents;

    /**
     * 构造解析器。
     *
     * @param documents 文档仓库（懒取，避免无 DB 的测试上下文启动失败）
     */
    public ToolSpaceResolver(ObjectProvider<DocumentRepository> documents) {
        this.documents = documents;
    }

    /**
     * 解析一次工具调用的知识空间。
     *
     * @param args 工具入参（可空）
     * @return 空间 ID；无法确定时为 {@link #UNKNOWN}
     */
    public String resolve(Map<String, Object> args) {
        String direct = firstArg(args);
        if (direct != null) {
            return direct;
        }
        String fromMdc = text(MDC.get(MDC_KB));
        if (fromMdc == null) {
            fromMdc = text(MDC.get("spaceId"));
        }
        if (fromMdc != null) {
            return fromMdc;
        }
        if (args == null) {
            return UNKNOWN;
        }
        String byDoc = kbOf(asLong(args.get("docId")));
        if (byDoc != null) {
            return byDoc;
        }
        return byVisibleDocs(args.get("__visibleDocIds"));
    }

    /** 入参显式空间字段。 */
    private String firstArg(Map<String, Object> args) {
        if (args == null) {
            return null;
        }
        for (String key : ARG_KEYS) {
            String v = text(args.get(key));
            if (v != null) {
                return v;
            }
        }
        return null;
    }

    /** 可见文档集合：只有全部属于同一空间时才采用，避免多空间请求被错误归并。 */
    private String byVisibleDocs(Object visible) {
        if (!(visible instanceof Collection<?> docs) || docs.isEmpty()) {
            return UNKNOWN;
        }
        Set<String> kbs = new LinkedHashSet<>();
        for (Object doc : docs) {
            String kb = kbOf(asLong(doc));
            if (kb != null) {
                kbs.add(kb);
                if (kbs.size() > 1) {
                    return UNKNOWN;
                }
            }
        }
        return kbs.size() == 1 ? kbs.iterator().next() : UNKNOWN;
    }

    /** 文档 ID → kb_id；仓库不可用或文档不存在时返回 null。 */
    private String kbOf(Long docId) {
        if (docId == null) {
            return null;
        }
        DocumentRepository repo = documents.getIfAvailable();
        if (repo == null) {
            return null;
        }
        try {
            return repo.findById(docId).map(DocEntity::getKbId).map(this::text).orElse(null);
        } catch (RuntimeException ex) {
            // 反查失败只降级为 unknown，不影响工具调用与打点
            return null;
        }
    }

    /** 字符串归一化：空白视为缺失。 */
    private String text(Object raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.toString().trim();
        return s.isEmpty() ? null : s;
    }

    /** 宽松数字解析：支持 Number 与纯数字字符串。 */
    private Long asLong(Object raw) {
        if (raw instanceof Number n) {
            return n.longValue();
        }
        if (raw instanceof String s) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
}
