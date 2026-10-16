package com.rag.agent.common;

import lombok.Data;

import java.util.List;

/**
 * ============================================================================
 * 分页结果包装 PageResult&lt;T&gt;（契约 §4 公共层）
 * ----------------------------------------------------------------------------
 * 职责：
 *   封装列表分页数据（records + total）。P1 文档列表为简单全量返回，
 *   本类为后续 P2/P3 列表分页预留统一结构。
 *
 * @param <T> 记录元素类型
 */
@Data
public class PageResult<T> {

    /** 当前页数据 */
    private List<T> records;

    /** 总记录数 */
    private long total;

    /** 当前页码（从 1 开始） */
    private int pageNum;

    /** 每页大小 */
    private int pageSize;

    /**
     * 构造分页结果。
     *
     * @param records  当前页数据
     * @param total    总数
     * @param pageNum  页码
     * @param pageSize 页大小
     * @param <T>      元素类型
     * @return 分页对象
     */
    public static <T> PageResult<T> of(List<T> records, long total, int pageNum, int pageSize) {
        PageResult<T> p = new PageResult<>();
        p.setRecords(records);
        p.setTotal(total);
        p.setPageNum(pageNum);
        p.setPageSize(pageSize);
        return p;
    }
}
