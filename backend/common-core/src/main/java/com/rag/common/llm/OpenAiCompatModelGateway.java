package com.rag.common.llm;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.config.LlmProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.netty.http.client.HttpClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * ============================================================================
 * OpenAI 兼容 Chat 网关（P5：通用化，不绑定具体厂商；Ollama/DeepSeek/通义同协议）
 * ----------------------------------------------------------------------------
 * 请求：POST {base-url}/chat/completions
 * 条件装配：rag.llm.gateway-type=openai-compat（缺省即此实现）；
 *   未来加原生协议实现类时用 @ConditionalOnProperty(name="rag.llm.gateway-type",
 *   havingValue="deepseek") 互斥装配，本类不再加载。
 *
 * P5 完善点：
 *   - api-key 非空时自动加 Authorization: Bearer；空则不发鉴权头（本地 Ollama 无需）；
 *   - 连接超时（netty connector）与读取超时（block）分离；
 *   - 统一异常映射：HTTP 4xx(401/403/404 等)/连接失败/读取超时/空响应，
 *     一律 → BizException(LLM_UNAVAILABLE)，上层不区分厂商，日志记录原始状态码。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "rag.llm.gateway-type", havingValue = "openai-compat", matchIfMissing = true)
public class OpenAiCompatModelGateway implements ModelGateway {

    /** LLM 配置 */
    private final LlmProperties props;

    /** 共享 Builder */
    private final WebClient.Builder webClientBuilder;

    /** 实际 WebClient */
    private WebClient webClient;

    /** JSON 序列化（tool_calls.arguments 组装与解析） */
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * Spring 构造注入。
     *
     * @param props            LLM 配置
     * @param webClientBuilder 共享 Builder
     */
    @Autowired
    public OpenAiCompatModelGateway(LlmProperties props, WebClient.Builder webClientBuilder) {
        this.props = props;
        this.webClientBuilder = webClientBuilder;
    }

    /**
     * 测试包可见注入点：指向 MockWebServer。
     *
     * @param webClient 测试 WebClient
     */
    void setWebClient(WebClient webClient) {
        this.webClient = webClient;
    }

    /** 启动时按 base-url + 连接超时 + 可选鉴权构建 WebClient。 */
    @PostConstruct
    public void init() {
        // 连接超时（netty 层）：快速暴露网络不通；读取超时由 block(Duration) 控制
        HttpClient httpClient = HttpClient.create()
                .responseTimeout(Duration.ofSeconds(props.getTimeoutSeconds()));
        WebClient.Builder b = webClientBuilder.baseUrl(props.getBaseUrl())
                .clientConnector(new org.springframework.http.client.reactive.ReactorClientHttpConnector(httpClient));
        // P5：api-key 非空才加 Bearer 鉴权头；空串（本地 Ollama）不发
        if (props.getApiKey() != null && !props.getApiKey().isBlank()) {
            b.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + props.getApiKey());
            log.info("[OpenAiCompatModelGateway] 已启用 API Key 鉴权（base-url={}）", props.getBaseUrl());
        }
        this.webClient = b.build();
        log.info("[OpenAiCompatModelGateway] 初始化 base-url={}, model={}, gateway={}, connectTimeout={}s, readTimeout={}s",
                props.getBaseUrl(), props.getModel(), props.getGatewayType(),
                props.getConnectTimeoutSeconds(), props.getTimeoutSeconds());
    }

    /**
     * 统一发起 chat/completions 请求并解析为 Map（chat 与 chatWithTools 共用）。
     *
     * @param body 请求体
     * @return 响应 Map
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> postChat(Map<String, Object> body) {
        try {
            return webClient.post()
                    .uri("/chat/completions")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(Map.class)
                    .block(Duration.ofSeconds(props.getTimeoutSeconds()));
        } catch (WebClientResponseException e) {
            // P5：HTTP 4xx/5xx（401 鉴权失败/404 模型不存在/429 限流等）→ 统一 LLM_UNAVAILABLE
            log.error("[OpenAiCompatModelGateway] chat/completions HTTP {}: {}",
                    e.getStatusCode().value(), e.getResponseBodyAsString());
            throw new BizException(ErrorCode.LLM_UNAVAILABLE,
                    "LLM HTTP " + e.getStatusCode().value());
        } catch (Exception e) {
            // reactive block 把连接失败/超时包成 RuntimeException；按根因归类
            Throwable c = rootCause(e);
            if (c instanceof java.net.ConnectException || c instanceof java.net.SocketException) {
                log.error("[OpenAiCompatModelGateway] 连接失败 base-url={}: {}", props.getBaseUrl(), e.getMessage());
                throw new BizException(ErrorCode.LLM_UNAVAILABLE, "LLM 连接失败: " + props.getBaseUrl());
            }
            if (c instanceof java.util.concurrent.TimeoutException
                    || c instanceof IllegalStateException) {
                log.error("[OpenAiCompatModelGateway] 读取超时（{}s）: {}", props.getTimeoutSeconds(), e.getMessage());
                throw new BizException(ErrorCode.LLM_UNAVAILABLE, "LLM 读取超时");
            }
            log.error("[OpenAiCompatModelGateway] chat/completions 调用失败", e);
            throw new BizException(ErrorCode.LLM_UNAVAILABLE, e.getMessage());
        }
    }

    /** 取异常链根因。 */
    private Throwable rootCause(Throwable e) {
        Throwable c = e;
        while (c.getCause() != null && c.getCause() != c) {
            c = c.getCause();
        }
        return c;
    }

    /**
     * 校验响应非空且 choices 非空（统一空响应/choices 空 → LLM_UNAVAILABLE）。
     *
     * @param resp 响应 Map
     * @return choices[0].message
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> requireMessage(Map<String, Object> resp) {
        if (resp == null) {
            throw new BizException(ErrorCode.LLM_UNAVAILABLE, "空响应");
        }
        List<Map<String, Object>> choices = (List<Map<String, Object>>) resp.get("choices");
        if (choices == null || choices.isEmpty()) {
            throw new BizException(ErrorCode.LLM_UNAVAILABLE, "choices 为空");
        }
        return (Map<String, Object>) choices.get(0).get("message");
    }

    /**
     * 同步对话补全。
     *
     * @param messages 消息列表
     * @return 补全结果
     */
    @Override
    @SuppressWarnings("unchecked")
    public ChatResult chat(List<ChatMessage> messages) {
        try {
            List<Map<String, Object>> msgList = new ArrayList<>();
            for (ChatMessage m : messages) {
                Map<String, Object> mm = new HashMap<>();
                mm.put("role", m.role());
                mm.put("content", m.content());
                msgList.add(mm);
            }
            Map<String, Object> body = new HashMap<>();
            body.put("model", props.getModel());
            body.put("messages", msgList);
            body.put("temperature", props.getTemperature());
            body.put("stream", false);

            Map<String, Object> resp = postChat(body);
            Map<String, Object> message = requireMessage(resp);
            String answer = String.valueOf(message.getOrDefault("content", ""));

            // usage：OpenAI 兼容返回 token 统计；缺失则降级为本地粗估
            Usage usage = Usage.EMPTY;
            Map<String, Object> usageMap = (Map<String, Object>) resp.get("usage");
            if (usageMap != null) {
                usage = Usage.of(toInt(usageMap.get("prompt_tokens")),
                        toInt(usageMap.get("completion_tokens")), toInt(usageMap.get("total_tokens")));
            }
            return new ChatResult(answer, usage);
        } catch (BizException e) {
            throw e;
        }
    }

    /**
     * 带工具的对话补全（原生 function calling）。
     *
     * @param messages 富消息列表
     * @param tools    OpenAI tools schema 数组（空列表则退化为纯文本）
     * @return 补全结果（含工具调用决策）
     */
    @Override
    @SuppressWarnings("unchecked")
    public ToolChatResult chatWithTools(List<RichMessage> messages, List<Map<String, Object>> tools) {
        try {
            List<Map<String, Object>> msgList = new ArrayList<>();
            for (RichMessage m : messages) {
                Map<String, Object> mm = new HashMap<>();
                mm.put("role", m.role());
                mm.put("content", m.content() == null ? "" : m.content());
                if (m.toolCallId() != null) {
                    mm.put("tool_call_id", m.toolCallId());
                    mm.put("name", m.toolName());
                }
                if (m.toolCalls() != null && !m.toolCalls().isEmpty()) {
                    List<Map<String, Object>> tcs = new ArrayList<>();
                    for (ToolCall tc : m.toolCalls()) {
                        Map<String, Object> tcm = new HashMap<>();
                        tcm.put("id", tc.id());
                        tcm.put("type", "function");
                        String argsJson;
                        try {
                            argsJson = JSON.writeValueAsString(tc.args() == null ? Map.of() : tc.args());
                        } catch (Exception jex) {
                            argsJson = "{}";
                        }
                        tcm.put("function", Map.of("name", tc.name(), "arguments", argsJson));
                        tcs.add(tcm);
                    }
                    mm.put("tool_calls", tcs);
                }
                msgList.add(mm);
            }
            Map<String, Object> body = new HashMap<>();
            body.put("model", props.getModel());
            body.put("messages", msgList);
            body.put("temperature", props.getTemperature());
            body.put("stream", false);
            if (tools != null && !tools.isEmpty()) {
                body.put("tools", tools);
                body.put("tool_choice", "auto");
            }

            Map<String, Object> resp = postChat(body);
            List<Map<String, Object>> choices = (List<Map<String, Object>>) resp.get("choices");
            Map<String, Object> message = requireMessage(resp);
            String answer = String.valueOf(message.getOrDefault("content", ""));
            String finishReason = String.valueOf(choices.get(0).getOrDefault("finish_reason", "stop"));

            // 解析 tool_calls
            List<ToolCall> toolCalls = new ArrayList<>();
            Object rawTcs = message.get("tool_calls");
            if (rawTcs instanceof List<?> list) {
                for (Object o : list) {
                    Map<String, Object> tc = (Map<String, Object>) o;
                    Map<String, Object> fn = (Map<String, Object>) tc.get("function");
                    String id = String.valueOf(tc.getOrDefault("id", "call_" + toolCalls.size()));
                    String name = String.valueOf(fn.get("name"));
                    Map<String, Object> args = parseArgs(String.valueOf(fn.getOrDefault("arguments", "{}")));
                    toolCalls.add(new ToolCall(id, name, args));
                }
            }

            Usage usage = Usage.EMPTY;
            Map<String, Object> usageMap = (Map<String, Object>) resp.get("usage");
            if (usageMap != null) {
                usage = Usage.of(toInt(usageMap.get("prompt_tokens")),
                        toInt(usageMap.get("completion_tokens")), toInt(usageMap.get("total_tokens")));
            }
            return new ToolChatResult(answer, finishReason, toolCalls, usage);
        } catch (BizException e) {
            throw e;
        }
    }

    /**
     * 宽松解析工具参数 JSON（模型偶尔输出坏 JSON，失败降级为空 Map）。
     *
     * @param json 参数 JSON 字符串
     * @return 参数 Map
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> parseArgs(String json) {
        try {
            return JSON.readValue(json, Map.class);
        } catch (Exception e) {
            log.warn("[OpenAiCompatModelGateway] 工具参数 JSON 解析失败，降级为空 Map: {}", json);
            return Map.of();
        }
    }

    /**
     * 当前模型名。
     *
     * @return 模型名
     */
    @Override
    public String modelName() {
        return props.getModel();
    }

    /**
     * P5-C：流式对话补全（stream=true）。
     * ----------------------------------------------------------------------------
     * POST /chat/completions {stream:true}，响应为 text/event-stream：
     *   每帧 `data: {choices[0].delta.content="..."}`，最后一帧 `data: [DONE]`。
     * WebClient 对 text/event-stream 按行解码，bodyToFlux(String) 逐个 data 载荷吐出。
     * 逐 token 回调 onToken → 上层直接转 SSE delta，达到真流式（非分段回放）。
     *
     * qwen3 thinking 取舍：delta.reasoning_content 为思考链，与 P5-A 对外只展示正文对齐，
     *   一律过滤不外发，仅累积 delta.content 作为用户可见答案。
     *
     * @param messages 上下文消息
     * @param onToken   逐 token 回调
     * @return 完整答案 + usage
     */
    @Override
    @SuppressWarnings("unchecked")
    public ChatResult streamChat(List<ChatMessage> messages, Consumer<String> onToken) {
        List<Map<String, Object>> msgList = new ArrayList<>();
        for (ChatMessage m : messages) {
            Map<String, Object> mm = new HashMap<>();
            mm.put("role", m.role());
            mm.put("content", m.content());
            msgList.add(mm);
        }
        Map<String, Object> body = new HashMap<>();
        body.put("model", props.getModel());
        body.put("messages", msgList);
        body.put("temperature", props.getTemperature());
        body.put("stream", true);

        StringBuilder full = new StringBuilder();
        try {
            webClient.post()
                    .uri("/chat/completions")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(body)
                    .retrieve()
                    .bodyToFlux(String.class)
                    .doOnNext(line -> {
                        if (line == null) return;
                        String s = line.trim();
                        if (s.isEmpty() || "[DONE]".equals(s)) return;
                        try {
                            Map<String, Object> chunk = JSON.readValue(s, Map.class);
                            List<Map<String, Object>> choices = (List<Map<String, Object>>) chunk.get("choices");
                            if (choices == null || choices.isEmpty()) return;
                            Map<String, Object> delta = (Map<String, Object>) choices.get(0).get("delta");
                            if (delta == null) return;
                            // qwen3 思考链：不外发，仅用户可见正文
                            Object content = delta.get("content");
                            if (content != null && !String.valueOf(content).isEmpty()) {
                                String piece = String.valueOf(content);
                                full.append(piece);
                                if (onToken != null) {
                                    onToken.accept(piece);
                                }
                            }
                        } catch (Exception parseEx) {
                            // 单行无法解析（心跳/注释行）忽略，不阻断流
                            log.debug("[stream] 忽略非数据行: {}", s);
                        }
                    })
                    .blockLast(Duration.ofSeconds(props.getTimeoutSeconds()));
        } catch (WebClientResponseException e) {
            log.error("[OpenAiCompat] stream HTTP {}: {}", e.getStatusCode().value(), e.getResponseBodyAsString());
            throw new BizException(ErrorCode.LLM_UNAVAILABLE, "LLM stream HTTP " + e.getStatusCode().value());
        } catch (Exception e) {
            Throwable c = rootCause(e);
            log.error("[OpenAiCompat] stream 调用失败: {}", e.getMessage());
            throw new BizException(ErrorCode.LLM_UNAVAILABLE, "LLM stream 失败: " + c.getMessage());
        }
        return new ChatResult(full.toString(), Usage.EMPTY);
    }

    /**
     * 宽松转 int（Number/字符串都兼容）。
     *
     * @param v 原始值
     * @return int 值（缺失为 0）
     */
    private int toInt(Object v) {
        if (v == null) {
            return 0;
        }
        if (v instanceof Number n) {
            return n.intValue();
        }
        return Integer.parseInt(String.valueOf(v));
    }
}
