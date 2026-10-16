package com.rag.agent.service.eval;

import java.util.List;

/**
 * ============================================================================
 * 检索评测指标 RagMetrics（P3：recall@k / precision@k / MRR / 幻觉率）
 * ----------------------------------------------------------------------------
 * 指标定义（演示口径，全部对 KB 类用例统计）：
 *   - recall@k       = 期望 docId 命中（出现在 top-k 结果中）的用例占比；
 *   - precision@k    = |命中的期望docId| / |返回的docId数|，按用例求平均；
 *   - MRR            = 第一个期望 docId 出现位置倒数（1/rank）的用例均值；
 *   - hallucinationRate = 幻觉用例占比（启发式：零命中但摘要未声明「未提及」，
 *     即「没有证据却强行作答」；天气/闲聊类不参与该口径）。
 *
 * 演示代码（Demo）：纯启发式判定幻觉，recall 只看 docId 是否命中；
 * 生产推荐写法（Prod）：
 *   - 精排评测接交叉编码器标注集，幻觉判定改 LLM-as-a-judge（双评+人工抽检）；
 *   - 指标按意图/文档维度切片，输出置信区间而非点估计。
 */
public record RagMetrics(double recallAtK, double precisionAtK,
                         double mrr, double hallucinationRate) {

    /**
     * 单条用例的统计原料（EvalService 逐条产出，本类只负责聚合）。
     *
     * @param kb               是否 KB 类用例（参与 recall/precision/MRR）
     * @param recall           本条 recall（0/1）
     * @param precision        本条 precision（命中期望数/返回数）
     * @param reciprocalRank   本条 RR（首个期望命中位置倒数，未中为 0）
     * @param hallucinated     本条是否幻觉（零命中仍强行作答）
     */
    public record CaseStat(boolean kb, double recall, double precision,
                           double reciprocalRank, boolean hallucinated) {
    }

    /**
     * 从逐条统计原料聚合为评测指标。
     *
     * @param stats 逐条统计
     * @return 聚合指标（无 KB 用例时对应指标为 0）
     */
    public static RagMetrics compute(List<CaseStat> stats) {
        if (stats == null || stats.isEmpty()) {
            return new RagMetrics(0, 0, 0, 0);
        }
        int kbCount = 0;
        double recallSum = 0, precisionSum = 0, rrSum = 0;
        int hallucinatedCount = 0;
        for (CaseStat s : stats) {
            if (s.kb()) {
                kbCount++;
                recallSum += s.recall();
                precisionSum += s.precision();
                rrSum += s.reciprocalRank();
            }
            if (s.hallucinated()) {
                hallucinatedCount++;
            }
        }
        int n = stats.size();
        return new RagMetrics(
                kbCount == 0 ? 0 : round3(recallSum / kbCount),
                kbCount == 0 ? 0 : round3(precisionSum / kbCount),
                kbCount == 0 ? 0 : round3(rrSum / kbCount),
                round3((double) hallucinatedCount / n));
    }

    /**
     * 保留 3 位小数（演示精度）。
     *
     * @param v 原始值
     * @return 四舍五入到 3 位
     */
    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
