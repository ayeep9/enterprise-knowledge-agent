package com.rag.agent.service.agent;

import com.rag.agent.service.llm.ModelGateway;
import com.rag.agent.service.llm.Usage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * QueryAnalyzer 单元测试：用手写 stub ModelGateway（不依赖真实 Ollama）验证
 * 「成功提取 rewritten_query / 坏输出回退原问题」两条路径。
 */
class QueryAnalyzerTest {

    /**
     * 构造 stub 网关。
     *
     * @param answer 固定返回的模型输出
     * @return ModelGateway stub
     */
    private ModelGateway stubGateway(String answer) {
        return new ModelGateway() {
            @Override
            public ChatResult chat(List<ChatMessage> messages) {
                return new ChatResult(answer, Usage.EMPTY);
            }

            @Override
            public String modelName() {
                return "stub-model";
            }
        };
    }

    @Test
    void validJson_extractsRewrittenQuery() {
        QueryAnalyzer analyzer = new QueryAnalyzer(
                stubGateway("{\"rewritten_query\":\"请假的审批流程是什么\"}"));
        String out = analyzer.rewrite("请假流程", List.of());
        assertEquals("请假的审批流程是什么", out);
    }

    @Test
    void outputWrappedInCodeFence_stillParses() {
        QueryAnalyzer analyzer = new QueryAnalyzer(stubGateway(
                "好的，改写结果如下：\n```json\n{\"rewritten_query\":\"企业版每月多少钱\"}\n```"));
        assertEquals("企业版每月多少钱", analyzer.rewrite("那它多少钱", List.of()));
    }

    @Test
    void garbageOutput_fallsBackToOriginal() {
        QueryAnalyzer analyzer = new QueryAnalyzer(stubGateway("今天天气不错啊"));
        String out = analyzer.rewrite("请假流程是什么", List.of());
        assertEquals("请假流程是什么", out, "坏输出必须回退原问题");
    }

    @Test
    void gatewayThrows_fallsBackToOriginal() {
        ModelGateway broken = new ModelGateway() {
            @Override
            public ChatResult chat(List<ChatMessage> messages) {
                throw new RuntimeException("LLM 不可用");
            }

            @Override
            public String modelName() {
                return "broken";
            }
        };
        QueryAnalyzer analyzer = new QueryAnalyzer(broken);
        String out = analyzer.rewrite("原始问题", List.of());
        assertTrue(out.equals("原始问题"), "异常路径必须回退，不得抛出");
    }
}
