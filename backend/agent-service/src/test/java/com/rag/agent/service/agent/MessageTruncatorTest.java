package com.rag.agent.service.agent;

import com.rag.agent.config.AgentProperties;
import com.rag.agent.service.llm.ModelGateway;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MessageTruncator 单元测试：token 预算滑窗截断（system 永保、历史尾部保留）。
 */
class MessageTruncatorTest {

    /**
     * 构造被测截断器（预算 300 token）。
     *
     * @return 截断器
     */
    private MessageTruncator truncatorWithBudget(int budget) {
        AgentProperties props = new AgentProperties();
        props.setMaxContextTokens(budget);
        return new MessageTruncator(props);
    }

    @Test
    void systemMessage_alwaysKept() {
        List<ModelGateway.RichMessage> msgs = new ArrayList<>();
        msgs.add(ModelGateway.RichMessage.of("system", "你是知识库助手"));
        msgs.add(ModelGateway.RichMessage.of("user", "问题"));
        List<ModelGateway.RichMessage> out = truncatorWithBudget(50).fit(msgs);
        assertEquals(2, out.size(), "预算极紧时 system 与当前问题都应保留");
        assertEquals("system", out.get(0).role());
    }

    @Test
    void oldHistory_dropped_slidingWindow() {
        // 小预算 20：system 保留；尾部最新问题保留；最老一条 user 历史被滑窗裁掉
        MessageTruncator t = truncatorWithBudget(20);
        List<ModelGateway.RichMessage> msgs = new ArrayList<>();
        msgs.add(ModelGateway.RichMessage.of("system", "系统提示"));
        msgs.add(ModelGateway.RichMessage.of("user", "aaa1 aaa2 aaa3 aaa4 aaa5")); // 最老
        msgs.add(ModelGateway.RichMessage.of("assistant", "bbbb1 bbbb2 bbbb3 bbbb4 bbbb5"));
        msgs.add(ModelGateway.RichMessage.of("user", "最新的问题是什么呢"));   // 最新
        List<ModelGateway.RichMessage> out = t.fit(msgs);
        // 不变量 1：尾部最新消息必须保留
        assertEquals("user", out.get(out.size() - 1).role(), "最近一条消息必须保留");
        // 不变量 2：system 必须保留
        assertEquals("system", out.get(0).role(), "system 必须保留");
        // 不变量 3：发生了裁剪（输出少于输入）
        assertTrue(out.size() < msgs.size(), "小预算下应裁掉部分历史");
        // 不变量 4：最老一条 aaa 历史必须被裁掉（滑动窗口从尾部保留）
        assertTrue(out.stream().noneMatch(m -> m.content().startsWith("aaa1")),
                "最老历史应被滑窗裁剪");
    }

    @Test
    void truncateToolOutput_cutsLongText() {
        AgentProperties props = new AgentProperties();
        props.setToolOutputMaxChars(10);
        MessageTruncator t = new MessageTruncator(props);
        String longText = "一二三四五六七八九十十一十二";
        String out = t.truncateToolOutput(longText);
        assertTrue(out.startsWith("一二三四五六七八九十"));
        assertTrue(out.contains("截断"));
    }
}
