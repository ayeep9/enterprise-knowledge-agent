package com.rag.agent.service.agent;

import com.rag.agent.config.AgentProperties;
import com.rag.agent.service.llm.ModelGateway;
import com.rag.agent.service.llm.TokenCounter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * ============================================================================
 * 消息截断器 MessageTruncator（P2：token 预算滑窗截断）
 * ----------------------------------------------------------------------------
 * 策略（契约：系统提示与检索片段优先保留）：
 *   1. system 消息全部保留，不计入可裁剪预算；
 *   2. 其余消息（历史/工具回灌）按时间倒序滑窗保留，直到预算耗尽；
 *   3. 被裁掉的中段历史直接丢弃（最老的先丢，最近对话永远保留）；
 *   4. 工具输出另有字符上限截断（防止单条工具结果打爆上下文）。
 *
 * 演示代码（Demo）：用 TokenCounter 粗估 token（CJK 一字一 token）；
 * 生产推荐写法（Prod）：接入模型真实 tokenizer（qwen tiktoken 扩展），
 *   超长历史先做摘要压缩（LLM 总结再入上下文）。
 */
@Slf4j
@Component
public class MessageTruncator {

    /** Agent 参数（预算配置） */
    private final AgentProperties props;

    /**
     * Spring 构造注入。
     *
     * @param props Agent 参数
     */
    public MessageTruncator(AgentProperties props) {
        this.props = props;
    }

    /**
     * 按预算裁剪消息列表（system 永保，历史尾部滑窗保留）。
     *
     * @param messages 原始消息序列（含 system/历史/工具回灌/当前问题）
     * @return 裁剪后的消息序列（保持原相对顺序）
     */
    public List<ModelGateway.RichMessage> fit(List<ModelGateway.RichMessage> messages) {
        int budget = props.getMaxContextTokens();
        // 1) 先统计 system 占用
        int systemTokens = 0;
        for (ModelGateway.RichMessage m : messages) {
            if ("system".equals(m.role())) {
                systemTokens += TokenCounter.estimate(m.content());
            }
        }
        int left = Math.max(0, budget - systemTokens);

        // 2) 从尾部向前滑窗保留（最近的消息永远优先）；窗口一旦断裂，
        //    更老的非系统消息一律丢弃，但 system 无论位置永远无条件保留
        Set<Integer> kept = new HashSet<>();
        boolean windowBroken = false;
        for (int i = messages.size() - 1; i >= 0; i--) {
            ModelGateway.RichMessage m = messages.get(i);
            if ("system".equals(m.role())) {
                kept.add(i);
                continue;
            }
            if (windowBroken) {
                continue;
            }
            int t = TokenCounter.estimate(m.content());
            if (t <= left) {
                kept.add(i);
                left -= t;
            } else {
                // 这条都放不下，更老的非系统消息一律丢弃（窗口断裂）
                windowBroken = true;
            }
        }
        List<ModelGateway.RichMessage> out = new ArrayList<>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            if (kept.contains(i)) {
                out.add(messages.get(i));
            }
        }
        int dropped = messages.size() - out.size();
        if (dropped > 0) {
            log.info("[MessageTruncator] 预算={} 裁剪消息 {} 条，保留 {} 条", budget, dropped, out.size());
        }
        return out;
    }

    /**
     * 截断工具输出（防止单条超长工具结果打爆上下文）。
     *
     * @param output 工具原始输出
     * @return 截断后文本（超长追加省略标记）
     */
    public String truncateToolOutput(String output) {
        if (output == null) {
            return "";
        }
        int max = props.getToolOutputMaxChars();
        if (output.length() <= max) {
            return output;
        }
        return output.substring(0, max) + "……[工具输出已截断]";
    }
}
