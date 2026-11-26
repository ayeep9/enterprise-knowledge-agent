package com.rag.kb.mining;

/**
 * 挖掘审计出口（P29 交付物 9）：tool_name=kb-mining，可被 P12 审计查询检索。
 */
public interface MiningAuditSink {

    /** 挖掘批次。 */
    void onMining(String kbId, String operator, int total, int hardCases, String detail);

    /** 数据集导出（含条数与文件哈希）。 */
    void onExport(String kbId, String batchId, String format, int rows, String sha256, String operator);

    /** 重索引触发/撤销/完成。 */
    void onReindex(Long taskId, String kbId, String reason, String operator, String detail);
}
