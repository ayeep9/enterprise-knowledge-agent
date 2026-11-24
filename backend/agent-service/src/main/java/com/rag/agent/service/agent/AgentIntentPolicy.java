package com.rag.agent.service.agent;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ============================================================================
 * 意图与高危策略 AgentIntentPolicy（P26：双引擎共享的唯一策略源）
 * ----------------------------------------------------------------------------
 * 为什么抽出来：
 *   P26 新增 SpringAI Alibaba 主线后，自研 MainAgent 与主线引擎必须对
 *   「什么算高危 / 怎么解析 docId / 什么算天气/闲聊」给出完全一致的判定，
 *   否则会出现同一句话在两套引擎下走不同链路（门禁④/⑦不可复现）。
 *   因此把原 MainAgent 内的常量与规则提取到此，MainAgent 改为委托调用。
 */
public final class AgentIntentPolicy {

    /** 高危意图：删除类关键词 */
    public static final Pattern HIGH_RISK = Pattern.compile("(删除|删掉|移除)");

    /** 天气类关键词（演示确定性路由） */
    public static final String[] WEATHER_KW =
            {"天气", "气温", "下雨", "降水", "weather", "温度多少", "冷不冷", "热不热", " degrees"};

    /** 闲聊类关键词 */
    public static final String[] CHITCHAT_KW =
            {"你好", "您好", "hi", "hello", "嗨", "谢谢", "感谢", "再见", "早上好", "下午好", "晚上好"};

    /** 删除类问句中的 docId 解析规则（关键字后 6 个非数字字符以内的首个数字） */
    private static final Pattern DOC_ID =
            Pattern.compile("(?:删除|删掉|移除|文档|doc\\s*#?|id)\\D{0,6}?(\\d+)");

    private AgentIntentPolicy() {
    }

    /**
     * 意图识别（演示确定性规则：高危 > 天气 > 闲聊 > RAG）。
     *
     * @param query 用户问题
     * @return HIGH_RISK / WEATHER / CHITCHAT / RAG
     */
    public static String detectIntent(String query) {
        if (query == null) {
            return "RAG";
        }
        String q = query.toLowerCase();
        if (HIGH_RISK.matcher(query).find()) {
            return "HIGH_RISK";
        }
        for (String kw : WEATHER_KW) {
            if (q.contains(kw)) {
                return "WEATHER";
            }
        }
        for (String kw : CHITCHAT_KW) {
            if (q.contains(kw)) {
                return "CHITCHAT";
            }
        }
        return "RAG";
    }

    /** 是否删除类高危请求。 */
    public static boolean isHighRisk(String query) {
        return query != null && HIGH_RISK.matcher(query).find();
    }

    /**
     * 意图原因（DECISION 事件 detail.reason，两套引擎共用文案）。
     */
    public static String intentReason(String intent) {
        return switch (intent) {
            case "HIGH_RISK" -> "检测到删除类高危动作，需人工审批后执行";
            case "WEATHER" -> "问题含天气/气温类关键词，路由天气子代理";
            case "CHITCHAT" -> "问候/致谢类闲聊，主代理直接回答";
            default -> "内部知识类问题，路由 RAG 子代理检索后作答";
        };
    }

    /**
     * 从删除类问句确定性解析目标文档编号（绝不回退 -1）。
     *
     * @param query 用户问题
     * @return 文档编号；未携带显式编号返回 null
     */
    public static Long parseDeleteDocId(String query) {
        if (query == null) {
            return null;
        }
        Matcher m = DOC_ID.matcher(query);
        return m.find() ? Long.parseLong(m.group(1)) : null;
    }
}
