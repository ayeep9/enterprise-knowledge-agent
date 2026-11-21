package com.rag.agent.toolkit.session;

import com.rag.agent.toolkit.config.SessionProperties;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageDeserializer;
import dev.langchain4j.data.message.ChatMessageSerializer;
import dev.langchain4j.data.message.SystemMessage;
import jakarta.transaction.Transactional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ============================================================================
 * 会话管理器 SessionManager（P13）
 * ----------------------------------------------------------------------------
 * 职责：会话创建 / 追加消息 / 加载上下文（含自动压缩）/ 快照 / 分页历史 /
 *       归档 / 软删除 / TTL 淘汰 / 运行态。
 *
 * 设计要点：
 *   1. 归属校验：所有读写都经 {@link #requireEntity}，非归属用户抛
 *      {@link SessionAccessDeniedException}（Controller → 403），管理员可通过
 *      admin=true 跨用户查询；
 *   2. 过期即失效：加载前判定 expireAt，过期会话标记 EXPIRED 并拒绝读取，
 *      定时任务 {@link SessionCleanupScheduler} 批量淘汰；
 *   3. 自动压缩：未压缩消息字符数超过 compress-threshold 且条数超过
 *      keep-recent-messages 时，用 P10 桥接模型把较早消息折叠为一条摘要
 *      （seq 复用首条被折叠消息），失败只告警并降级为「不压缩 + 截断」；
 *   4. 异步落库：appendAsync 复用 approvalExecutor，主对话不等待；写失败仅告警；
 *   5. 关闭开关（enabled=false）直接拒绝持久化，由
 *      {@link SessionChatMemoryProvider} 退化为内存会话（门禁④）。
 *
 * 消息内容存 LangChain4j 官方 JSON（ChatMessageSerializer），System/User/Ai/
 * ToolExecutionResult 结构无损。
 * ============================================================================
 */
public class SessionManager {

    private static final Logger log = LoggerFactory.getLogger(SessionManager.class);

    /** 摘要行前缀（加载后作为 SystemMessage 呈现给模型）。 */
    public static final String SUMMARY_PREFIX = "[历史摘要] ";

    /** 摘要行取「首个有效消息 seq - 1」，多次压缩递减，保证始终排在保留消息之前且不与历史摘要同号。 */
    static final int SUMMARY_SEQ_OFFSET = 1;

    private final AgentSessionRepository sessions;

    private final AgentSessionMessageRepository messages;

    private final SessionProperties properties;

    private final ObjectProvider<MemoryCompressor> compressors;

    private final Executor executor;

    private final AtomicLong created = new AtomicLong();

    private final AtomicLong appended = new AtomicLong();

    private final AtomicLong compressed = new AtomicLong();

    private final AtomicLong compressFailures = new AtomicLong();

    private final AtomicLong expired = new AtomicLong();

    private final AtomicLong denied = new AtomicLong();

    private final AtomicLong writeFailures = new AtomicLong();

    private volatile String lastCompressError;

    /**
     * 精简构造器（无异步线程池 / 无压缩器，仅测试或降级装配）。
     *
     * @param sessions   会话仓库
     * @param messages   消息仓库
     * @param properties 配置
     */
    public SessionManager(AgentSessionRepository sessions, AgentSessionMessageRepository messages,
                          SessionProperties properties) {
        this(sessions, messages, properties, null, null);
    }

    /**
     * 完整构造器。
     *
     * @param sessions    会话仓库
     * @param messages    消息仓库
     * @param properties  配置
     * @param compressors 压缩器提供者（可空）
     * @param executor    异步线程池（可空 → 同步写入）
     */
    public SessionManager(AgentSessionRepository sessions, AgentSessionMessageRepository messages,
                          SessionProperties properties, ObjectProvider<MemoryCompressor> compressors,
                          Executor executor) {
        this.sessions = sessions;
        this.messages = messages;
        this.properties = properties;
        this.compressors = compressors;
        this.executor = executor;
    }

    /**
     * 创建会话。
     *
     * @param userId 归属用户
     * @param title  标题（空则默认）
     * @return 会话视图
     */
    @Transactional
    public SessionVO create(String userId, String title) {
        requireEnabled();
        LocalDateTime now = LocalDateTime.now();
        SessionEntity entity = new SessionEntity();
        entity.setUserId(requireUser(userId));
        entity.setTitle(normalizeTitle(title));
        entity.setStatus(SessionStatus.ACTIVE);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        entity.setExpireAt(properties.expireAt(now));
        sessions.save(entity);
        created.incrementAndGet();
        log.info("[Session] 创建会话 id={} user={} ttl={}s expireAt={}", entity.getId(), entity.getUserId(),
                properties.getTtlSeconds(), entity.getExpireAt());
        return SessionVO.from(SessionBO.from(entity));
    }

    /**
     * 追加一条消息（同步）。
     *
     * @param sessionId 会话 ID
     * @param userId    当前用户
     * @param message   LangChain4j 消息
     * @return 消息 BO
     */
    @Transactional
    public SessionMessageBO append(Long sessionId, String userId, ChatMessage message) {
        requireEnabled();
        SessionEntity entity = requireEntity(sessionId, userId, false);
        return doAppend(entity, message);
    }

    /**
     * 异步追加消息：复用 approvalExecutor，落库失败仅告警（主对话不阻塞、不中断）。
     *
     * @param sessionId 会话 ID
     * @param userId    当前用户
     * @param message   消息
     */
    public void appendAsync(Long sessionId, String userId, ChatMessage message) {
        if (!properties.isEnabled()) {
            return;
        }
        boolean async = properties.isAsyncWrite() && executor != null;
        if (!async) {
            try {
                append(sessionId, userId, message);
                maybeCompressQuietly(sessionId, userId);
            } catch (RuntimeException ex) {
                writeFailures.incrementAndGet();
                log.warn("[Session] 同步写入失败（不阻断对话） sessionId={} err={}: {}", sessionId,
                        ex.getClass().getSimpleName(), ex.getMessage());
            }
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    append(sessionId, userId, message);
                    maybeCompressQuietly(sessionId, userId);
                } catch (RuntimeException ex) {
                    writeFailures.incrementAndGet();
                    log.warn("[Session] 异步写入失败（不阻断对话） sessionId={} err={}: {}", sessionId,
                            ex.getClass().getSimpleName(), ex.getMessage());
                }
            });
        } catch (RejectedExecutionException ex) {
            writeFailures.incrementAndGet();
            log.warn("[Session] 会话线程池已满，消息未落库（不阻断对话） sessionId={}", sessionId);
        }
    }

    /**
     * 加载会话上下文（有效消息，已折叠行跳过；必要时压缩或截断）。
     *
     * @param sessionId 会话 ID
     * @param userId    当前用户
     * @param admin     是否管理员
     * @return LangChain4j 消息列表（按对话顺序）
     */
    @Transactional
    public List<ChatMessage> loadChatMessages(Long sessionId, String userId, boolean admin) {
        SessionEntity entity = requireEntity(sessionId, userId, admin);
        List<SessionMessageEntity> rows = messages.findBySessionIdAndCompressedFalseOrderBySeqAsc(entity.getId());
        boolean degraded = false;
        if (properties.isAutoCompress() && needsCompress(rows)) {
            CompressOutcome outcome = compress(entity, rows);
            if (outcome.compressed()) {
                rows = messages.findBySessionIdAndCompressedFalseOrderBySeqAsc(entity.getId());
            } else {
                degraded = true;
            }
        }
        int max = properties.clampedMaxMessages();
        boolean truncated = false;
        if (rows.size() > max) {
            rows = rows.subList(rows.size() - max, rows.size());
            truncated = true;
            degraded = true;
            log.warn("[Session] 会话 {} 有效消息 {} 条超过上限 {}，已截断保留最近消息（压缩降级）",
                    entity.getId(), max, max);
        }
        List<ChatMessage> out = new ArrayList<>(rows.size());
        for (SessionMessageEntity row : rows) {
            ChatMessage parsed = parse(row);
            if (parsed != null) {
                out.add(parsed);
            }
        }
        log.info("[Session] 加载会话 id={} 有效消息={} 压缩降级={} 截断={}", entity.getId(), out.size(),
                degraded, truncated);
        return out;
    }

    /**
     * 会话快照（元信息 + 最近 N 条有效消息）。
     *
     * @param sessionId 会话 ID
     * @param userId    当前用户
     * @param admin     是否管理员
     * @param limit     快照消息上限（<=0 表示全部）
     * @return 视图
     */
    public SessionVO snapshot(Long sessionId, String userId, boolean admin, int limit) {
        SessionEntity entity = requireEntity(sessionId, userId, admin);
        List<SessionMessageEntity> rows = messages.findBySessionIdAndCompressedFalseOrderBySeqAsc(entity.getId());
        if (limit > 0 && rows.size() > limit) {
            rows = rows.subList(rows.size() - limit, rows.size());
        }
        return SessionVO.from(SessionBO.from(entity), SessionMessageVO.from(rows));
    }

    /**
     * 分页历史消息（含已折叠行，供回溯）。
     *
     * @param sessionId 会话 ID
     * @param userId    当前用户
     * @param admin     是否管理员
     * @param page      页码（0 起）
     * @param size      每页条数
     * @return {total,page,size,pages,items}
     */
    public Map<String, Object> pagedMessages(Long sessionId, String userId, boolean admin, int page, int size) {
        SessionEntity entity = requireEntity(sessionId, userId, admin);
        int maxPageSize = properties.clampedPageSize();
        int pageSize = Math.min(Math.max(1, size), maxPageSize);
        int pageNo = Math.max(0, page);
        Page<SessionMessageEntity> result = messages.findBySessionIdOrderBySeqAsc(entity.getId(),
                PageRequest.of(pageNo, pageSize));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("total", result.getTotalElements());
        data.put("page", pageNo);
        data.put("size", pageSize);
        data.put("pages", result.getTotalPages());
        data.put("items", SessionMessageVO.from(result.getContent()));
        return data;
    }

    /**
     * 用户会话列表（最近活跃优先）。
     *
     * @param userId 用户
     * @param page   页码
     * @param size   每页条数
     * @return {total,page,size,pages,items}
     */
    public Map<String, Object> listByUser(String userId, int page, int size) {
        requireEnabled();
        int maxPageSize = properties.clampedPageSize();
        int pageSize = Math.min(Math.max(1, size), maxPageSize);
        int pageNo = Math.max(0, page);
        Page<SessionEntity> result = sessions.findByUserIdAndDeletedFalseOrderByUpdatedAtDesc(
                requireUser(userId), PageRequest.of(pageNo, pageSize));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("total", result.getTotalElements());
        data.put("page", pageNo);
        data.put("size", pageSize);
        data.put("pages", result.getTotalPages());
        data.put("items", result.getContent().stream().map(SessionBO::from).map(SessionVO::from).toList());
        return data;
    }

    /**
     * 归档会话（只读）。
     *
     * @param sessionId 会话 ID
     * @param userId    当前用户
     * @param admin     是否管理员
     * @return 视图
     */
    @Transactional
    public SessionVO archive(Long sessionId, String userId, boolean admin) {
        SessionEntity entity = requireEntity(sessionId, userId, admin);
        if (entity.getStatus() != SessionStatus.ACTIVE) {
            throw new IllegalStateException("仅 ACTIVE 会话可归档，当前状态=" + entity.getStatus());
        }
        entity.setStatus(SessionStatus.ARCHIVED);
        entity.setUpdatedAt(LocalDateTime.now());
        sessions.save(entity);
        log.info("[Session] 归档会话 id={} user={}", entity.getId(), entity.getUserId());
        return SessionVO.from(SessionBO.from(entity));
    }

    /**
     * 软删除会话。
     *
     * @param sessionId 会话 ID
     * @param userId    当前用户
     * @param admin     是否管理员
     * @return 视图
     */
    @Transactional
    public SessionVO softDelete(Long sessionId, String userId, boolean admin) {
        SessionEntity entity = requireEntity(sessionId, userId, admin);
        LocalDateTime now = LocalDateTime.now();
        entity.setDeleted(true);
        entity.setDeletedAt(now);
        entity.setStatus(SessionStatus.DELETED);
        entity.setUpdatedAt(now);
        sessions.save(entity);
        log.info("[Session] 软删除会话 id={} user={}", entity.getId(), entity.getUserId());
        return SessionVO.from(SessionBO.from(entity));
    }

    /**
     * 清空会话消息（保留会话行）。
     *
     * @param sessionId 会话 ID
     * @param userId    当前用户
     * @param admin     是否管理员
     * @return 删除行数
     */
    @Transactional
    public int clearMessages(Long sessionId, String userId, boolean admin) {
        SessionEntity entity = requireEntity(sessionId, userId, admin);
        int deleted = messages.deleteBySessionId(entity.getId());
        entity.setMessageCount(0);
        entity.setCharCount(0);
        entity.setCompressedCount(0);
        entity.setUpdatedAt(LocalDateTime.now());
        sessions.save(entity);
        log.info("[Session] 清空会话消息 id={} 删除={}行", entity.getId(), deleted);
        return deleted;
    }

    /**
     * 手动触发压缩（门禁③取证）。
     *
     * @param sessionId 会话 ID
     * @param userId    当前用户
     * @param admin     是否管理员
     * @return {compressed,foldedMessages,degraded,error,summaryChars,messageCount,charCount}
     */
    @Transactional
    public Map<String, Object> compressNow(Long sessionId, String userId, boolean admin) {
        SessionEntity entity = requireEntity(sessionId, userId, admin);
        List<SessionMessageEntity> rows = messages.findBySessionIdAndCompressedFalseOrderBySeqAsc(entity.getId());
        CompressOutcome outcome;
        if (rows.size() <= properties.clampedKeepRecent()) {
            outcome = CompressOutcome.degraded("消息条数不足以压缩（<= keep-recent-messages）");
        } else {
            outcome = compress(entity, rows);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("compressed", outcome.compressed());
        data.put("foldedMessages", outcome.foldedMessages());
        data.put("degraded", outcome.degraded());
        data.put("error", outcome.error());
        data.put("summaryChars", outcome.summaryChars());
        data.put("messageCount", entity.getMessageCount());
        data.put("charCount", entity.getCharCount());
        return data;
    }

    /**
     * TTL 批量淘汰：到期且 ACTIVE 的会话标记 EXPIRED（不物理删除，保留审计）。
     *
     * @param batch 单批上限
     * @return 处理条数
     */
    @Transactional
    public int cleanupExpired(int batch) {
        if (!properties.isCleanupEnabled()) {
            return 0;
        }
        int limit = Math.max(1, batch);
        List<SessionEntity> expiredList = sessions.findExpired(LocalDateTime.now(), PageRequest.of(0, limit));
        for (SessionEntity entity : expiredList) {
            entity.setStatus(SessionStatus.EXPIRED);
            entity.setUpdatedAt(LocalDateTime.now());
            sessions.save(entity);
        }
        if (!expiredList.isEmpty()) {
            expired.addAndGet(expiredList.size());
            log.info("[Session] TTL 淘汰会话 {} 个（标记 EXPIRED）", expiredList.size());
        }
        return expiredList.size();
    }

    /**
     * 会话运行态（/internal/session/status）。
     *
     * @return 状态 Map
     */
    public Map<String, Object> status() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("enabled", properties.isEnabled());
        map.put("autoCompress", properties.isAutoCompress());
        map.put("ttlSeconds", properties.getTtlSeconds());
        map.put("maxMessageCount", properties.getMaxMessageCount());
        map.put("compressThreshold", properties.getCompressThreshold());
        map.put("keepRecentMessages", properties.getKeepRecentMessages());
        map.put("summaryMaxChars", properties.getSummaryMaxChars());
        map.put("compressTimeoutMs", properties.clampedCompressTimeout());
        map.put("cleanupEnabled", properties.isCleanupEnabled());
        map.put("cleanupFixedDelayMs", properties.getCleanupFixedDelayMs());
        map.put("asyncWrite", properties.isAsyncWrite());
        map.put("chatEnabled", properties.isChatEnabled());
        map.put("executor", executor == null ? "inline" : executor.getClass().getSimpleName());
        map.put("compressor", compressorAvailable() ? "bridge-chat-model" : "unavailable");
        map.put("created", created.get());
        map.put("appended", appended.get());
        map.put("compressed", compressed.get());
        map.put("compressFailures", compressFailures.get());
        map.put("expired", expired.get());
        map.put("denied", denied.get());
        map.put("writeFailures", writeFailures.get());
        map.put("lastCompressError", lastCompressError);
        try {
            map.put("totalSessions", sessions.countByDeletedFalse());
            map.put("activeSessions", sessions.countByStatusAndDeletedFalse(SessionStatus.ACTIVE));
            map.put("archivedSessions", sessions.countByStatusAndDeletedFalse(SessionStatus.ARCHIVED));
            map.put("expiredSessions", sessions.countByStatusAndDeletedFalse(SessionStatus.EXPIRED));
        } catch (RuntimeException ex) {
            map.put("dbError", ex.getClass().getSimpleName() + ": " + ex.getMessage());
        }
        return map;
    }

    /**
     * 是否启用持久化。
     *
     * @return true=启用
     */
    public boolean isEnabled() {
        return properties.isEnabled();
    }

    /**
     * 配置快照（供 ChatMemory 构造）。
     *
     * @return 配置
     */
    public SessionProperties properties() {
        return properties;
    }

    /**
     * 越权拒绝次数（门禁⑤取证用）。
     *
     * @return 次数
     */
    public long deniedCount() {
        return denied.get();
    }

    /**
     * 压缩成功次数（门禁③取证用）。
     *
     * @return 次数
     */
    public long compressCount() {
        return compressed.get();
    }

    /**
     * 压缩失败次数（门禁③降级取证用）。
     *
     * @return 次数
     */
    public long compressFailureCount() {
        return compressFailures.get();
    }

    /**
     * 最近一次压缩失败原因（成功时清空）。
     *
     * @return 原因，可为 null
     */
    public String lastCompressError() {
        return lastCompressError;
    }

    /**
     * 归属校验并返回会话（Controller 复用）。
     *
     * @param sessionId 会话 ID
     * @param userId    当前用户
     * @param admin     是否管理员
     * @return 会话 BO
     */
    public SessionBO requireSession(Long sessionId, String userId, boolean admin) {
        return SessionBO.from(requireEntity(sessionId, userId, admin));
    }

    /**
     * 归属 + 状态校验。
     *
     * @param sessionId 会话 ID
     * @param userId    当前用户
     * @param admin     是否管理员
     * @return 实体
     */
    SessionEntity requireEntity(Long sessionId, String userId, boolean admin) {
        requireEnabled();
        if (sessionId == null) {
            throw new IllegalArgumentException("sessionId 不能为空");
        }
        SessionEntity entity = sessions.findById(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("会话不存在: " + sessionId));
        if (entity.isDeleted() || entity.getStatus() == SessionStatus.DELETED) {
            throw new IllegalArgumentException("会话已删除: " + sessionId);
        }
        if (entity.getStatus() == SessionStatus.EXPIRED
                || (entity.getExpireAt() != null && !entity.getExpireAt().isAfter(LocalDateTime.now()))) {
            if (entity.getStatus() != SessionStatus.EXPIRED) {
                entity.setStatus(SessionStatus.EXPIRED);
                entity.setUpdatedAt(LocalDateTime.now());
                sessions.save(entity);
            }
            throw new IllegalStateException("会话已过期: " + sessionId);
        }
        if (!admin && !entity.getUserId().equals(userId)) {
            denied.incrementAndGet();
            log.warn("[Session] 越权访问拦截 sessionId={} owner={} current={}", sessionId,
                    entity.getUserId(), userId);
            throw new SessionAccessDeniedException("无权访问会话 " + sessionId);
        }
        return entity;
    }

    private SessionMessageBO doAppend(SessionEntity entity, ChatMessage message) {
        if (message == null) {
            throw new IllegalArgumentException("消息不能为空");
        }
        if (!properties.isEnabled()) {
            throw new IllegalStateException("会话持久化已关闭");
        }
        if (entity.getStatus() == SessionStatus.ARCHIVED) {
            throw new IllegalStateException("会话已归档，禁止追加消息");
        }
        String json = ChatMessageSerializer.messageToJson(message);
        int chars = textLength(json);
        LocalDateTime now = LocalDateTime.now();
        SessionMessageEntity row = new SessionMessageEntity();
        row.setSessionId(entity.getId());
        row.setSeq(nextSeq(entity.getId()));
        row.setRole(message.type() == null ? "UNKNOWN" : message.type().name());
        row.setContent(json);
        row.setCharCount(chars);
        row.setCreatedAt(now);
        messages.save(row);

        entity.setMessageCount(entity.getMessageCount() + 1);
        entity.setCharCount(entity.getCharCount() + chars);
        entity.setUpdatedAt(now);
        entity.setExpireAt(properties.expireAt(now));
        sessions.save(entity);
        appended.incrementAndGet();
        log.info("[Session] 追加消息 sessionId={} seq={} role={} chars={} 累计字符={}", entity.getId(),
                row.getSeq(), row.getRole(), chars, entity.getCharCount());
        return SessionMessageBO.from(row);
    }

    private void maybeCompressQuietly(Long sessionId, String userId) {
        if (!properties.isAutoCompress()) {
            return;
        }
        try {
            SessionEntity entity = sessions.findById(sessionId).orElse(null);
            if (entity == null || entity.getStatus() != SessionStatus.ACTIVE) {
                return;
            }
            List<SessionMessageEntity> rows =
                    messages.findBySessionIdAndCompressedFalseOrderBySeqAsc(entity.getId());
            if (needsCompress(rows)) {
                compress(entity, rows);
            }
        } catch (RuntimeException ex) {
            compressFailures.incrementAndGet();
            lastCompressError = ex.getClass().getSimpleName() + ": " + ex.getMessage();
            log.warn("[SessionCompress] 自动压缩异常（不阻断对话） sessionId={} err={}: {}", sessionId,
                    ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    /**
     * 是否需要压缩：条数 > keep + 1 且未压缩字符数超过阈值。
     *
     * @param rows 有效消息
     * @return true=需要
     */
    boolean needsCompress(List<SessionMessageEntity> rows) {
        if (rows == null || rows.size() <= properties.clampedKeepRecent() + 1) {
            return false;
        }
        long chars = rows.stream().mapToLong(SessionMessageEntity::getCharCount).sum();
        return chars > properties.clampedThreshold();
    }

    /**
     * 执行压缩：折叠较早消息为一条摘要，失败降级不改数据。
     *
     * @param entity 会话
     * @param rows   有效消息（升序）
     * @return 结果
     */
    CompressOutcome compress(SessionEntity entity, List<SessionMessageEntity> rows) {
        MemoryCompressor compressor = compressors == null ? null : compressors.getIfAvailable();
        if (compressor == null) {
            compressFailures.incrementAndGet();
            lastCompressError = "MemoryCompressor 未装配";
            log.warn("[SessionCompress] 压缩器未装配，跳过压缩 sessionId={}", entity.getId());
            return CompressOutcome.degraded("MemoryCompressor 未装配");
        }
        int keep = properties.clampedKeepRecent();
        int foldCount = rows.size() - keep;
        List<SessionMessageEntity> head = rows.subList(0, foldCount);
        List<ChatMessage> history = new ArrayList<>(head.size());
        for (SessionMessageEntity row : head) {
            ChatMessage parsed = parse(row);
            if (parsed != null) {
                history.add(parsed);
            }
        }
        CompressResult result = compressor.compress(history, properties.getSummaryMaxChars(),
                properties.clampedCompressTimeout());
        if (!result.success()) {
            compressFailures.incrementAndGet();
            lastCompressError = result.error();
            log.warn("[SessionCompress] 会话 {} 压缩失败，降级为不压缩+截断 err={}", entity.getId(),
                    result.error());
            return CompressOutcome.degraded(result.error());
        }
        int maxSeq = head.get(head.size() - 1).getSeq();
        int folded = messages.markCompressed(entity.getId(), maxSeq);
        SessionMessageEntity summary = new SessionMessageEntity();
        summary.setSessionId(entity.getId());
        summary.setSeq(rows.get(0).getSeq() - SUMMARY_SEQ_OFFSET);
        summary.setRole("SUMMARY");
        String summaryText = SUMMARY_PREFIX + result.summary();
        summary.setContent(ChatMessageSerializer.messageToJson(SystemMessage.from(summaryText)));
        summary.setCharCount(summaryText.length());
        summary.setCreatedAt(LocalDateTime.now());
        messages.save(summary);
        refreshCounters(entity);
        compressed.incrementAndGet();
        lastCompressError = null;
        log.info("[SessionCompress] 会话 {} 压缩成功 折叠={}条 摘要={}字 累计压缩={}次", entity.getId(),
                folded, result.summary().length(), entity.getCompressCount());
        return CompressOutcome.ok(folded, result.summary().length());
    }

    private void refreshCounters(SessionEntity entity) {
        List<SessionMessageEntity> active =
                messages.findBySessionIdAndCompressedFalseOrderBySeqAsc(entity.getId());
        entity.setMessageCount((int) messages.countBySessionId(entity.getId()));
        entity.setCompressedCount((int) messages.countBySessionIdAndCompressedTrue(entity.getId()));
        entity.setCharCount(active.stream().mapToInt(SessionMessageEntity::getCharCount).sum());
        entity.setCompressCount(entity.getCompressCount() + 1);
        entity.setCompressedAt(LocalDateTime.now());
        entity.setUpdatedAt(LocalDateTime.now());
        sessions.save(entity);
    }

    private int nextSeq(Long sessionId) {
        return messages.findTopBySessionIdOrderBySeqDesc(sessionId).map(m -> m.getSeq() + 1).orElse(0);
    }

    private ChatMessage parse(SessionMessageEntity row) {
        try {
            ChatMessage message = ChatMessageDeserializer.messageFromJson(row.getContent());
            if (message == null) {
                log.warn("[Session] 消息反序列化为空 sessionId={} seq={}", row.getSessionId(), row.getSeq());
            }
            return message;
        } catch (RuntimeException ex) {
            log.warn("[Session] 消息反序列化失败，跳过 sessionId={} seq={} err={}", row.getSessionId(),
                    row.getSeq(), ex.getMessage());
            return null;
        }
    }

    private static int textLength(String json) {
        String text = SessionMessageVO.extractText(json);
        return text == null ? json.length() : text.length();
    }

    private static String normalizeTitle(String title) {
        if (title == null || title.isBlank()) {
            return "新会话";
        }
        String trimmed = title.trim();
        return trimmed.length() <= 200 ? trimmed : trimmed.substring(0, 200);
    }

    private static String requireUser(String userId) {
        String user = userId == null || userId.isBlank() ? null : userId.trim();
        if (user == null) {
            throw new IllegalArgumentException("userId 不能为空");
        }
        return user;
    }

    private void requireEnabled() {
        if (!properties.isEnabled()) {
            throw new IllegalStateException("会话持久化已关闭（ai.agent.toolkit.session.enabled=false）");
        }
    }

    private boolean compressorAvailable() {
        return compressors != null && compressors.getIfAvailable() != null;
    }

    /** 定时清理协作者可见的配置读取。 */
    public boolean cleanupEnabled() {
        return properties.isCleanupEnabled();
    }
}