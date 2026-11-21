package com.rag.agent.toolkit.web;

import com.rag.agent.toolkit.invoke.ToolInvocationAspect;
import com.rag.agent.toolkit.session.SessionAccessDeniedException;
import com.rag.agent.toolkit.session.SessionBO;
import com.rag.agent.toolkit.session.SessionManager;
import com.rag.agent.toolkit.session.SessionMessageBO;
import com.rag.agent.toolkit.session.SessionVO;
import com.rag.common.ApiResponse;
import com.rag.common.context.UserContext;
import com.rag.common.repository.UserRepository;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * ============================================================================
 * 会话接口 SessionController（P13 交付物 6）
 * ----------------------------------------------------------------------------
 *   POST   /internal/session                    : 创建会话 {title?}
 *   GET    /internal/session/list               : 我的会话分页
 *   GET    /internal/session/{id}               : 会话快照（元信息 + 最近消息）
 *   GET    /internal/session/{id}/messages      : 历史消息分页（含已折叠行）
 *   POST   /internal/session/{id}/messages      : 追加消息 {role?, text}
 *   POST   /internal/session/{id}/archive       : 归档
 *   DELETE /internal/session/{id}               : 软删除
 *   POST   /internal/session/{id}/compress      : 手动触发记忆压缩
 *   POST   /internal/session/chat               : {sessionId, message} 多轮问答（持久化上下文）
 *   GET    /internal/session/status             : 开关/计数/压缩器状态
 *
 * 鉴权：X-Internal-Token 由 InternalAuthFilter 校验；用户身份取 UserContext；
 * 普通用户仅能访问自己的会话（越权 403），管理员可跨用户查询。
 * Bean 名显式声明为 agentSessionController：gateway 已有
 * com.rag.gateway.controller.SessionController（/api/sessions），同名会导致
 * ConflictingBeanDefinitionException（实测 P13 启动时踩到）。
 * ============================================================================
 */
@RestController("agentSessionController")
@RequestMapping("/internal/session")
public class SessionController {

    private static final Logger log = LoggerFactory.getLogger(SessionController.class);

    private final SessionManager manager;

    private final ObjectProvider<ChatModel> chatModels;

    private final ObjectProvider<UserRepository> users;

    /**
     * 构造控制器。
     *
     * @param manager    会话管理器
     * @param chatModels 桥接 ChatModel（可空：模型未就绪）
     * @param users      用户仓库（判定管理员）
     */
    public SessionController(SessionManager manager, ObjectProvider<ChatModel> chatModels,
                             ObjectProvider<UserRepository> users) {
        this.manager = manager;
        this.chatModels = chatModels;
        this.users = users;
    }

    /**
     * 创建会话。
     *
     * @param body {title?}
     * @return 会话视图
     */
    @PostMapping
    public ResponseEntity<ApiResponse<SessionVO>> create(@RequestBody(required = false) Map<String, Object> body) {
        try {
            Object title = body == null ? null : body.get("title");
            return ResponseEntity.ok(ApiResponse.ok(manager.create(UserContext.currentUserId(),
                    title == null ? null : String.valueOf(title))));
        } catch (RuntimeException ex) {
            return error(ex);
        }
    }

    /**
     * 我的会话分页。
     *
     * @param page 页码
     * @param size 每页条数
     * @return 分页数据
     */
    @GetMapping("/list")
    public ResponseEntity<ApiResponse<Map<String, Object>>> list(@RequestParam(defaultValue = "0") int page,
                                                                @RequestParam(defaultValue = "20") int size) {
        try {
            return ResponseEntity.ok(ApiResponse.ok(manager.listByUser(UserContext.currentUserId(), page, size)));
        } catch (RuntimeException ex) {
            return error(ex);
        }
    }

    /**
     * 会话快照。
     *
     * @param id    会话 ID
     * @param limit 最近消息条数
     * @return 快照
     */
    @GetMapping("/{id}")
    public ResponseEntity<ApiResponse<SessionVO>> snapshot(@PathVariable Long id,
                                                           @RequestParam(defaultValue = "20") int limit) {
        try {
            String current = UserContext.currentUserId();
            return ResponseEntity.ok(ApiResponse.ok(manager.snapshot(id, current, isAdmin(current), limit)));
        } catch (RuntimeException ex) {
            return error(ex);
        }
    }

    /**
     * 历史消息分页。
     *
     * @param id   会话 ID
     * @param page 页码
     * @param size 每页条数
     * @return 分页数据
     */
    @GetMapping("/{id}/messages")
    public ResponseEntity<ApiResponse<Map<String, Object>>> messages(@PathVariable Long id,
                                                                    @RequestParam(defaultValue = "0") int page,
                                                                    @RequestParam(defaultValue = "20") int size) {
        try {
            String current = UserContext.currentUserId();
            return ResponseEntity.ok(ApiResponse.ok(manager.pagedMessages(id, current, isAdmin(current),
                    page, size)));
        } catch (RuntimeException ex) {
            return error(ex);
        }
    }

    /**
     * 追加消息（同步落库）。
     *
     * @param id   会话 ID
     * @param body {role?, text}
     * @return 消息 BO
     */
    @PostMapping("/{id}/messages")
    public ResponseEntity<ApiResponse<SessionMessageBO>> append(@PathVariable Long id,
                                                               @RequestBody Map<String, Object> body) {
        try {
            Object text = body == null ? null : body.get("text");
            if (text == null || String.valueOf(text).isBlank()) {
                return ResponseEntity.badRequest().body(ApiResponse.fail(400, "text 不能为空"));
            }
            ChatMessage message = toMessage(body.get("role"), String.valueOf(text));
            return ResponseEntity.ok(ApiResponse.ok(manager.append(id, UserContext.currentUserId(), message)));
        } catch (RuntimeException ex) {
            return error(ex);
        }
    }

    /**
     * 归档会话。
     *
     * @param id 会话 ID
     * @return 会话视图
     */
    @PostMapping("/{id}/archive")
    public ResponseEntity<ApiResponse<SessionVO>> archive(@PathVariable Long id) {
        try {
            String current = UserContext.currentUserId();
            return ResponseEntity.ok(ApiResponse.ok(manager.archive(id, current, isAdmin(current))));
        } catch (RuntimeException ex) {
            return error(ex);
        }
    }

    /**
     * 软删除会话。
     *
     * @param id 会话 ID
     * @return 会话视图
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<ApiResponse<SessionVO>> delete(@PathVariable Long id) {
        try {
            String current = UserContext.currentUserId();
            return ResponseEntity.ok(ApiResponse.ok(manager.softDelete(id, current, isAdmin(current))));
        } catch (RuntimeException ex) {
            return error(ex);
        }
    }

    /**
     * 手动压缩。
     *
     * @param id 会话 ID
     * @return 压缩结果
     */
    @PostMapping("/{id}/compress")
    public ResponseEntity<ApiResponse<Map<String, Object>>> compress(@PathVariable Long id) {
        try {
            String current = UserContext.currentUserId();
            return ResponseEntity.ok(ApiResponse.ok(manager.compressNow(id, current, isAdmin(current))));
        } catch (RuntimeException ex) {
            return error(ex);
        }
    }

    /**
     * 多轮问答：加载持久化上下文 → 桥接模型生成 → 双向落库。
     *
     * @param body {sessionId, message, system?}
     * @return {sessionId, reply, contextMessages, model}
     */
    @PostMapping("/chat")
    public ResponseEntity<ApiResponse<Map<String, Object>>> chat(@RequestBody(required = false) Map<String, Object> body) {
        try {
            if (!manager.isEnabled()) {
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                        .body(ApiResponse.fail(503, "会话持久化已关闭（ai.agent.toolkit.session.enabled=false）"));
            }
            Object sidRaw = body == null ? null : body.get("sessionId");
            Object messageRaw = body == null ? null : body.get("message");
            if (sidRaw == null) {
                return ResponseEntity.badRequest().body(ApiResponse.fail(400, "sessionId 不能为空"));
            }
            if (messageRaw == null || String.valueOf(messageRaw).isBlank()) {
                return ResponseEntity.badRequest().body(ApiResponse.fail(400, "message 不能为空"));
            }
            Long sessionId = Long.parseLong(String.valueOf(sidRaw).trim());
            String current = UserContext.currentUserId();
            boolean admin = isAdmin(current);
            ChatModel model = chatModels.getIfAvailable();
            if (model == null) {
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                        .body(ApiResponse.fail(503, "模型未就绪（桥接 ChatModel 不可用，Ollama 可能已停止）"));
            }
            List<ChatMessage> context = new ArrayList<>(manager.loadChatMessages(sessionId, current, admin));
            Object system = body.get("system");
            if (system != null && !String.valueOf(system).isBlank()) {
                context.add(0, SystemMessage.from(String.valueOf(system)));
            }
            String userText = String.valueOf(messageRaw);
            context.add(UserMessage.from(userText));
            ChatResponse response;
            MDC.put(ToolInvocationAspect.MDC_SESSION, String.valueOf(sessionId));
            try {
                response = model.chat(context);
            } finally {
                MDC.remove(ToolInvocationAspect.MDC_SESSION);
            }
            String reply = response.aiMessage() == null ? "" : response.aiMessage().text();
            manager.append(sessionId, current, UserMessage.from(userText));
            manager.append(sessionId, current, AiMessage.from(reply));
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("sessionId", sessionId);
            data.put("reply", reply);
            data.put("contextMessages", context.size());
            data.put("model", response.modelName());
            return ResponseEntity.ok(ApiResponse.ok(data));
        } catch (NumberFormatException ex) {
            return ResponseEntity.badRequest().body(ApiResponse.fail(400, "sessionId 必须为数字"));
        } catch (RuntimeException ex) {
            return error(ex);
        }
    }

    /**
     * 会话模块运行态。
     *
     * @return 状态
     */
    @GetMapping("/status")
    public ResponseEntity<ApiResponse<Map<String, Object>>> status() {
        try {
            return ResponseEntity.ok(ApiResponse.ok(manager.status()));
        } catch (RuntimeException ex) {
            return error(ex);
        }
    }

    private ChatMessage toMessage(Object role, String text) {
        String r = role == null ? "user" : String.valueOf(role).toLowerCase(Locale.ROOT);
        return switch (r) {
            case "system" -> SystemMessage.from(text);
            case "ai", "assistant" -> AiMessage.from(text);
            default -> UserMessage.from(text);
        };
    }

    private boolean isAdmin(String userId) {
        UserRepository repository = users.getIfAvailable();
        if (repository == null || userId == null) {
            return false;
        }
        return repository.findById(userId).map(u -> "ADMIN".equalsIgnoreCase(u.getRole())).orElse(false);
    }

    @SuppressWarnings("unchecked")
    private <T> ResponseEntity<ApiResponse<T>> error(RuntimeException ex) {
        if (ex instanceof SessionAccessDeniedException) {
            log.warn("[Session] 越权访问: {}", ex.getMessage());
            return (ResponseEntity<ApiResponse<T>>) (ResponseEntity<?>) ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.fail(403, ex.getMessage()));
        }
        if (ex instanceof IllegalArgumentException) {
            String message = ex.getMessage() == null ? "非法请求" : ex.getMessage();
            boolean notFound = message.contains("不存在") || message.contains("已删除");
            return (ResponseEntity<ApiResponse<T>>) (ResponseEntity<?>) ResponseEntity
                    .status(notFound ? HttpStatus.NOT_FOUND : HttpStatus.BAD_REQUEST)
                    .body(ApiResponse.fail(notFound ? 404 : 400, message));
        }
        if (ex instanceof IllegalStateException) {
            String message = ex.getMessage() == null ? "会话不可用" : ex.getMessage();
            HttpStatus status = message.contains("已关闭") || message.contains("已过期")
                    ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.CONFLICT;
            return (ResponseEntity<ApiResponse<T>>) (ResponseEntity<?>) ResponseEntity.status(status)
                    .body(ApiResponse.fail(status.value(), message));
        }
        log.error("[Session] 接口异常: {}", ex.getMessage(), ex);
        return (ResponseEntity<ApiResponse<T>>) (ResponseEntity<?>) ResponseEntity
                .status(HttpStatus.INTERNAL_SERVER_ERROR).body(ApiResponse.fail(500, ex.getMessage()));
    }
}
