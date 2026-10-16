package com.rag.agent.service.retrieve;

import java.util.Collection;
import java.util.stream.Collectors;

/**
 * ============================================================================
 * 权限过滤器 PermissionFilter（契约 §6：权限过滤在 Milvus 检索时下推）
 * ----------------------------------------------------------------------------
 * 职责：
 *   把「用户可见 doc_id 集合」编译为 Milvus 标量过滤表达式
 *   `doc_id in [1,2,3]`，随 ANN 搜索一起下推到向量库，
 *   保证召回阶段物理上拿不到无权限文档的片段。
 *
 * 演示代码（Demo）：
 *   - 仅按 doc_permission 表过滤；
 * 生产推荐写法（Prod）：
 *   - 表达式带缓存、超 IN 列表上限时改 JOIN/二分查询、
 *   - 文档级权限变更后注意 Milvus 过滤不缓存结果（Milvus 默认实时过滤）。
 */
public final class PermissionFilter {

    /** 工具类禁止实例化 */
    private PermissionFilter() {
    }

    /**
     * 判断用户是否至少可见一个文档。
     *
     * @param visibleDocIds 可见 doc_id 集合
     * @return true=有权限视角；false=完全无权限
     */
    public static boolean hasAnyVisibleDoc(Collection<Long> visibleDocIds) {
        return visibleDocIds != null && !visibleDocIds.isEmpty();
    }

    /**
     * 生成 Milvus 过滤表达式。
     *
     * @param visibleDocIds 可见 doc_id 集合（调用前须先用 {@link #hasAnyVisibleDoc} 判断）
     * @return 形如 `doc_id in [1,2,3]` 的表达式；空集合返回空串（调用方应提前拦截）
     */
    public static String buildFilterExpression(Collection<Long> visibleDocIds) {
        if (!hasAnyVisibleDoc(visibleDocIds)) {
            return "";
        }
        // 排序后输出，保证表达式稳定（便于日志与缓存）
        String ids = visibleDocIds.stream().sorted()
                .map(String::valueOf)
                .collect(Collectors.joining(","));
        return "doc_id in [" + ids + "]";
    }
}
