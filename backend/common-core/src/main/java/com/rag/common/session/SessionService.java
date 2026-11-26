package com.rag.common.session;

import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.dto.response.MessageDTO;
import com.rag.common.dto.response.SessionDTO;
import com.rag.common.entity.ChatMessageEntity;
import com.rag.common.entity.SessionEntity;
import com.rag.common.repository.ChatMessageRepository;
import com.rag.common.repository.SessionRepository;
import com.rag.common.tenant.TenantGuard;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * ============================================================================
 * 会话服务 SessionService（契约 §6：/api/sessions*）
 * ----------------------------------------------------------------------------
 * 职责：会话 CRUD + 消息全量读写；近期窗口由 {@link SessionMemoryStore} 维护。
 */
@Slf4j
@Service
public class SessionService {

    /** 会话表 */
    private final SessionRepository sessionRepo;

    /** 消息表 */
    private final ChatMessageRepository messageRepo;

    /** Redis 窗口 */
    private final SessionMemoryStore memoryStore;

    /**
     * Spring 构造注入。
     *
     * @param sessionRepo 会话仓库
     * @param messageRepo 消息仓库
     * @param memoryStore  会话窗口存储
     */
    public SessionService(SessionRepository sessionRepo,
                          ChatMessageRepository messageRepo,
                          SessionMemoryStore memoryStore) {
        this.sessionRepo = sessionRepo;
        this.messageRepo = messageRepo;
        this.memoryStore = memoryStore;
    }

    /**
     * 创建会话。
     *
     * @param userId  用户 ID
     * @param title   标题（可空）
     * @return 新会话 DTO
     */
    public SessionDTO createSession(String userId, String title) {
        SessionEntity e = new SessionEntity();
        e.setUserId(userId);
        e.setTitle((title == null || title.isBlank()) ? "新会话" : title);
        e.setCreatedAt(LocalDateTime.now());
        e = sessionRepo.save(e);
        return SessionDTO.from(e);
    }

    /**
     * 列出用户会话。
     *
     * @param userId 用户 ID
     * @return 会话列表
     */
    public List<SessionDTO> listSessions(String userId) {
        List<SessionDTO> out = new ArrayList<>();
        for (SessionEntity e : sessionRepo.findByUserIdOrderByCreatedAtDesc(userId)) {
            out.add(SessionDTO.from(e));
        }
        return out;
    }

    /**
     * 列出会话消息（全量，正序）。
     *
     * @param sessionId 会话 ID
     * @param userId    用户 ID（校验归属）
     * @return 消息列表
     */
    public List<MessageDTO> listMessages(Long sessionId, String userId) {
        SessionEntity session = mustGetOwned(sessionId, userId);
        List<MessageDTO> out = new ArrayList<>();
        for (ChatMessageEntity m : messageRepo.findBySessionIdOrderByCreatedAtAsc(session.getSessionId())) {
            out.add(MessageDTO.from(m));
        }
        return out;
    }

    /**
     * 删除会话（级联删消息 + Redis key）。
     *
     * @param sessionId 会话 ID
     * @param userId    用户 ID（校验归属）
     */
    @Transactional
    public void deleteSession(Long sessionId, String userId) {
        SessionEntity session = mustGetOwned(sessionId, userId);
        List<ChatMessageEntity> msgs = messageRepo.findBySessionIdOrderByCreatedAtAsc(session.getSessionId());
        messageRepo.deleteAll(msgs);
        sessionRepo.delete(session);
        memoryStore.clear(sessionId);
    }

    /**
     * 追加一条消息并双写 Redis 窗口。
     *
     * @param sessionId 会话 ID
     * @param role      user/assistant
     * @param content   正文
     * @param tokenCount 估算 token
     * @return 落库后的消息实体
     */
    public ChatMessageEntity appendMessage(Long sessionId, String role, String content, int tokenCount) {
        ChatMessageEntity m = new ChatMessageEntity();
        m.setSessionId(sessionId);
        m.setRole(role);
        m.setContent(content);
        m.setTokenCount(tokenCount);
        m.setCreatedAt(LocalDateTime.now());
        m = messageRepo.save(m);
        memoryStore.appendRecent(sessionId, role, content);
        return m;
    }

    /**
     * 取会话近期历史（供 LLM 拼上下文，正序 user/assistant 交替）。
     *
     * @param sessionId 会话 ID
     * @param limit     最近条数上限
     * @return 消息实体列表
     */
    public List<ChatMessageEntity> recentHistory(Long sessionId, int limit) {
        List<ChatMessageEntity> desc = messageRepo.findBySessionIdOrderByCreatedAtDesc(
                sessionId, PageRequest.of(0, limit));
        List<ChatMessageEntity> asc = new ArrayList<>(desc);
        Collections.reverse(asc);
        return asc;
    }

    /**
     * 校验会话存在且归属用户。
     *
     * @param sessionId 会话 ID
     * @param userId    用户 ID
     * @return 会话实体
     */
    public SessionEntity mustGetOwned(Long sessionId, String userId) {
        TenantGuard guard = TenantGuard.get();
        if (guard != null) {
            guard.checkSession(sessionId);
        }
        return sessionRepo.findBySessionIdAndUserId(sessionId, userId)
                .orElseThrow(() -> new BizException(ErrorCode.SESSION_NOT_FOUND, "sessionId=" + sessionId));
    }
}
