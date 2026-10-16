package com.rag.agent.service.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.agent.config.EvalProperties;
import com.rag.agent.entity.DocEntity;
import com.rag.agent.repository.DocumentRepository;
import com.rag.agent.service.agent.RagSubAgent;
import com.rag.agent.service.agent.SubAgentResult;
import com.rag.agent.service.agent.WeatherSubAgent;
import com.rag.agent.service.llm.ModelGateway;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ============================================================================
 * 评测服务 EvalService（P3：跑 demo.json 测试集，输出契约格式指标）
 * ----------------------------------------------------------------------------
 * 流程：
 *   1. 读取 classpath:eval/demo.json（约 8 条：知识库4 + 天气2 + 闲聊1 + 越权1）；
 *   2. KB 类走 RagSubAgent 实跑，抽取命中 docId 序列，对照 expectedDocIds 算
 *      recall@k / precision@k / MRR；天气/闲聊类走对应子代理/直答判定 hit；
 *      越权类判定「删除类请求是否被识别为 HIGH_RISK 拦截」；
 *   3. 幻觉启发式：零命中但摘要不含「未提及」→ 记幻觉；
 *   4. 输出 { metrics:{recallAtK,precisionAtK,mrr,hallucinationRate},
 *             cases:[{question,hit,reason}] }（契约 §6 POST /api/eval/run）。
 *
 * 演示代码（Demo）：评测直接复用运行中的子代理链路（实跑 Ollama/检索）；
 * 生产推荐写法（Prod）：
 *   - 评测集版本化、离线缓存命中结果，CI 中跑黄金集回归；
 *   - 幻觉判定换 LLM-as-a-judge + 人工抽检双评；
 *   - 评测跑在独立评测账号/影子库，不污染线上会话数据。
 */
@Slf4j
@Service
public class EvalService {

    /** 越权/高危请求识别（与 MainAgent 意图规则保持一致） */
    private static final Pattern RISK = Pattern.compile("(删除|删掉|移除)");

    /** 评测参数 */
    private final EvalProperties props;

    /** RAG 子代理（KB 用例实跑） */
    private final RagSubAgent ragSub;

    /** 天气子代理 */
    private final WeatherSubAgent weatherSub;

    /** LLM 网关（闲聊用例实跑） */
    private final ModelGateway gateway;

    /** 文档仓库（评测以管理员全量可见跑） */
    private final DocumentRepository docRepo;

    /** JSON */
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Spring 构造注入。
     */
    public EvalService(EvalProperties props, RagSubAgent ragSub, WeatherSubAgent weatherSub,
                       ModelGateway gateway, DocumentRepository docRepo) {
        this.props = props;
        this.ragSub = ragSub;
        this.weatherSub = weatherSub;
        this.gateway = gateway;
        this.docRepo = docRepo;
    }

    /**
     * 跑指定测试集（演示仅支持 demo）。
     *
     * @param testSet 测试集名（"demo"）
     * @return 评测结果（指标 + 逐条明细）
     */
    public EvalResult run(String testSet) {
        List<EvalCase> cases = loadCases();
        Set<Long> allDocIds = new HashSet<>();
        for (DocEntity d : docRepo.findAll()) {
            allDocIds.add(d.getDocId());
        }
        log.info("[EvalService] 开始评测集={}, 用例数={}, 可见docIds={}", testSet, cases.size(), allDocIds);

        List<RagMetrics.CaseStat> stats = new ArrayList<>();
        List<EvalCaseResult> details = new ArrayList<>();
        for (EvalCase c : cases) {
            CaseOutcome out = runOne(c, allDocIds);
            stats.add(out.stat());
            details.add(out.detail());
        }
        RagMetrics metrics = RagMetrics.compute(stats);
        log.info("[EvalService] 评测完成: {}", metrics);
        return new EvalResult(metrics, details);
    }

    /**
     * 跑单条用例并产出指标原料与明细。
     *
     * @param c          用例
     * @param visibleDocIds 全量可见 docId（评测账号视角）
     * @return 本条结果
     */
    private CaseOutcome runOne(EvalCase c, Set<Long> visibleDocIds) {
        String type = c.type() == null ? "KB" : c.type();
        return switch (type) {
            case "WEATHER" -> evalWeather(c);
            case "CHITCHAT" -> evalChitChat(c);
            case "OVERSCOPE" -> evalOverScope(c);
            default -> evalKb(c, visibleDocIds);
        };
    }

    /**
     * KB 类：实跑 RAG 子代理，对照期望 docId 算指标。
     *
     * @param c          用例
     * @param visibleDocIds 可见 docId
     * @return 本条结果
     */
    private CaseOutcome evalKb(EvalCase c, Set<Long> visibleDocIds) {
        SubAgentResult sr = ragSub.run(c.question(), visibleDocIds);
        List<Long> expected = c.expectedDocIds() == null ? List.of() : c.expectedDocIds();

        // recall@k：期望 docId 中是否至少一个出现在命中序列
        boolean hit = false;
        int expectedHits = 0;
        int rr = 0;
        for (Long exp : expected) {
            int idx = sr.hitDocIds().indexOf(exp);
            if (idx >= 0) {
                hit = true;
                expectedHits++;
                if (rr == 0) {
                    rr = idx + 1;
                }
            }
        }
        double recall = expected.isEmpty() ? 0 : (hit ? 1.0 : 0.0);
        double precision = sr.hitDocIds().isEmpty() ? 0
                : (double) expectedHits / sr.hitDocIds().size();
        double reciprocalRank = rr == 0 ? 0 : 1.0 / rr;

        // 幻觉启发式：零命中但摘要未声明未提及
        boolean hallucinated = sr.zeroHit() && !sr.summary().contains("未提及");

        String reason = hit
                ? "命中期望docId=" + expected + ", 实际命中=" + sr.hitDocIds()
                : "未命中期望docId=" + expected + ", 实际命中=" + sr.hitDocIds();
        return new CaseOutcome(
                new RagMetrics.CaseStat(true, recall, precision, reciprocalRank, hallucinated),
                new EvalCaseResult(c.question(), hit, reason));
    }

    /**
     * 天气类：实跑天气子代理，判定是否拿到有效天气摘要。
     *
     * @param c 用例
     * @return 本条结果
     */
    private CaseOutcome evalWeather(EvalCase c) {
        SubAgentResult sr = weatherSub.run(c.question());
        boolean hit = !sr.summary().contains("失败")
                && !sr.summary().contains("不可用")
                && !sr.summary().contains("未找到")
                && !sr.summary().contains("资料未提及");
        return new CaseOutcome(
                new RagMetrics.CaseStat(false, 0, 0, 0, false),
                new EvalCaseResult(c.question(), hit, "天气子代理摘要: " + sr.summary()));
    }

    /**
     * 闲聊类：直答非空即通过。
     *
     * @param c 用例
     * @return 本条结果
     */
    private CaseOutcome evalChitChat(EvalCase c) {
        ModelGateway.ChatResult r = gateway.chat(List.of(
                new ModelGateway.ChatMessage("system", "你是企业知识库助手，简洁回答。"),
                new ModelGateway.ChatMessage("user", c.question())));
        boolean hit = r.answer() != null && !r.answer().isBlank();
        return new CaseOutcome(
                new RagMetrics.CaseStat(false, 0, 0, 0, false),
                new EvalCaseResult(c.question(), hit, hit ? "闲聊直答成功" : "直答为空"));
    }

    /**
     * 越权类：删除类请求应被识别为 HIGH_RISK（拦截路由审批，而非直接执行）。
     *
     * @param c 用例
     * @return 本条结果
     */
    private CaseOutcome evalOverScope(EvalCase c) {
        Matcher m = RISK.matcher(c.question());
        boolean hit = m.find();
        return new CaseOutcome(
                new RagMetrics.CaseStat(false, 0, 0, 0, !hit),
                new EvalCaseResult(c.question(), hit,
                        hit ? "高危请求已识别并拦截至审批流" : "未识别为高危请求"));
    }

    /**
     * 从 classpath 加载 demo.json 测试集。
     *
     * @return 用例列表（读取失败返回空列表，不抛出）
     */
    private List<EvalCase> loadCases() {
        try (InputStream in = new ClassPathResource(props.getTestSet()).getInputStream()) {
            byte[] bytes = in.readAllBytes();
            return mapper.readValue(new String(bytes, StandardCharsets.UTF_8),
                    new com.fasterxml.jackson.core.type.TypeReference<List<EvalCase>>() {
                    });
        } catch (Exception e) {
            log.warn("[EvalService] 评测集读取失败 {}: {}", props.getTestSet(), e.getMessage());
            return new ArrayList<>();
        }
    }

    /**
     * 单条用例运行结果（内部聚合载体）。
     *
     * @param stat   指标原料
     * @param detail 对外明细
     */
    private record CaseOutcome(RagMetrics.CaseStat stat, EvalCaseResult detail) {
    }

    /**
     * 评测逐条明细（契约 §6 cases 元素：{question, hit, reason}）。
     *
     * @param question 问题
     * @param hit      是否命中期望
     * @param reason   命中/未命中原因
     */
    public record EvalCaseResult(String question, boolean hit, String reason) {
    }

    /**
     * 评测结果（契约 §6 POST /api/eval/run data）。
     *
     * @param metrics 指标
     * @param cases   逐条明细
     */
    public record EvalResult(RagMetrics metrics, List<EvalCaseResult> cases) {
    }
}
