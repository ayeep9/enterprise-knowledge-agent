package com.rag.agent.toolkit.session;

import com.rag.agent.toolkit.config.SessionProperties;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ContextConfiguration;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 会话管理器 H2 真实 SQL 单测（P13 门禁①②③④）：
 * 持久化/重启加载、用户隔离、TTL 淘汰、自动压缩成功与失败降级、开关降级、分页/快照/软删/归档。
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.ANY)
@ContextConfiguration(classes = SessionManagerH2Test.Config.class)
class SessionManagerH2Test {

    /** 最小 JPA 上下文（模块内没有 @SpringBootApplication）。 */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    @org.springframework.context.annotation.Import(com.rag.common.tenant.TenantHibernateConfiguration.class)
    @EntityScan(basePackageClasses = SessionEntity.class)
    @EnableJpaRepositories(basePackageClasses = AgentSessionRepository.class)
    static class Config {
    }

    @Autowired
    private AgentSessionRepository sessions;

    @Autowired
    private AgentSessionMessageRepository messages;

    private SessionProperties properties;

    private MemoryCompressor compressor;

    private SessionManager manager;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        sessions.deleteAll();
        messages.deleteAll();
        properties = new SessionProperties();
        properties.setTtlSeconds(3600);
        properties.setCompressThreshold(200);
        properties.setKeepRecentMessages(2);
        properties.setMaxMessageCount(50);
        compressor = mock(MemoryCompressor.class);
        ObjectProvider<MemoryCompressor> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(compressor);
        manager = new SessionManager(sessions, messages, properties, provider, null);
    }

    private static UserMessage user(String text) {
        return UserMessage.from(text);
    }

    private static AiMessage ai(String text) {
        return AiMessage.from(text);
    }

    private static String longText(int chars) {
        return "会".repeat(chars);
    }

    @Test
    void persistsMessagesAndReloadsAfterRestart() {
        SessionVO created = manager.create("alice", "报销咨询");
        Long id = created.id();
        manager.append(id, "alice", user("差旅报销怎么走？"));
        manager.append(id, "alice", ai("先在系统提交，再由主管审批。"));
        manager.append(id, "alice", user("审批要多久？"));

        // 新实例 = 重启后重新装配，历史应完整可读且结构无损
        SessionManager restarted = new SessionManager(sessions, messages, properties, null, null);
        List<ChatMessage> history = restarted.loadChatMessages(id, "alice", false);

        assertThat(history).hasSize(3);
        assertThat(history.get(0)).isInstanceOf(UserMessage.class);
        assertThat(history.get(1)).isInstanceOf(AiMessage.class);
        assertThat(((AiMessage) history.get(1)).text()).isEqualTo("先在系统提交，再由主管审批。");
        assertThat(restarted.snapshot(id, "alice", false, 0).messageCount()).isEqualTo(3);
    }

    @Test
    void blocksCrossUserAccessButAllowsAdmin() {
        Long id = manager.create("alice", null).id();
        manager.append(id, "alice", user("私有内容"));

        assertThatThrownBy(() -> manager.loadChatMessages(id, "bob", false))
                .isInstanceOf(SessionAccessDeniedException.class)
                .hasMessageContaining("无权访问会话");
        assertThat(manager.loadChatMessages(id, "alice", true)).hasSize(1);
        assertThat(manager.deniedCount()).isEqualTo(1);
    }

    @Test
    void expiredSessionIsRejectedOnRead() {
        Long id = manager.create("alice", null).id();
        manager.append(id, "alice", user("过期前的消息"));
        SessionEntity entity = sessions.findById(id).orElseThrow();
        entity.setExpireAt(LocalDateTime.now().minusSeconds(5));
        sessions.save(entity);

        assertThatThrownBy(() -> manager.loadChatMessages(id, "alice", false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已过期");
        assertThat(sessions.findById(id).orElseThrow().getStatus()).isEqualTo(SessionStatus.EXPIRED);
    }

    @Test
    void cleanupMarksExpiredSessions() {
        Long a = manager.create("alice", null).id();
        Long b = manager.create("bob", null).id();
        for (SessionEntity entity : sessions.findAll()) {
            entity.setExpireAt(LocalDateTime.now().minusHours(1));
            sessions.save(entity);
        }

        assertThat(manager.cleanupExpired(10)).isEqualTo(2);
        assertThat(sessions.findById(a).orElseThrow().getStatus()).isEqualTo(SessionStatus.EXPIRED);
        assertThat(sessions.findById(b).orElseThrow().getStatus()).isEqualTo(SessionStatus.EXPIRED);
        assertThat(manager.cleanupExpired(10)).isZero();
    }

    @Test
    void cleanupCanBeDisabled() {
        properties.setCleanupEnabled(false);
        Long id = manager.create("alice", null).id();
        SessionEntity entity = sessions.findById(id).orElseThrow();
        entity.setExpireAt(LocalDateTime.now().minusHours(1));
        sessions.save(entity);

        assertThat(manager.cleanupExpired(10)).isZero();
        assertThat(sessions.findById(id).orElseThrow().getStatus()).isEqualTo(SessionStatus.ACTIVE);
    }

    @Test
    void autoCompressFoldsEarlierMessagesIntoSummary() {
        when(compressor.compress(any(), anyInt(), anyInt()))
                .thenReturn(CompressResult.ok("用户咨询报销流程，助手说明审批链路", 3, 12));
        Long id = manager.create("alice", null).id();
        for (int i = 0; i < 3; i++) {
            manager.append(id, "alice", user(longText(60) + i));
            manager.append(id, "alice", ai(longText(60) + i));
        }

        List<ChatMessage> loaded = manager.loadChatMessages(id, "alice", false);

        assertThat(loaded).hasSize(3);
        assertThat(loaded.get(0)).isInstanceOf(SystemMessage.class);
        assertThat(((SystemMessage) loaded.get(0)).text()).startsWith("[历史摘要] 用户咨询报销流程");
        assertThat(messages.countBySessionIdAndCompressedTrue(id)).isEqualTo(4);
        SessionEntity entity = sessions.findById(id).orElseThrow();
        assertThat(entity.getCompressCount()).isEqualTo(1);
        assertThat(entity.getCompressedAt()).isNotNull();
        assertThat(manager.compressCount()).isEqualTo(1);
    }

    @Test
    void compressFailureDegradesAndTruncates() {
        when(compressor.compress(any(), anyInt(), anyInt()))
                .thenReturn(CompressResult.fail("模型不可用", 4, 3));
        properties.setMaxMessageCount(3);
        Long id = manager.create("alice", null).id();
        for (int i = 0; i < 3; i++) {
            manager.append(id, "alice", user(longText(60) + i));
            manager.append(id, "alice", ai(longText(60) + i));
        }

        List<ChatMessage> loaded = manager.loadChatMessages(id, "alice", false);

        assertThat(loaded).hasSize(3);
        assertThat(messages.countBySessionIdAndCompressedTrue(id)).isZero();
        assertThat(manager.compressFailureCount()).isEqualTo(1);
        assertThat(manager.lastCompressError()).contains("模型不可用");
    }

    @Test
    void noCompressionWhenBelowThresholdOrTooFewMessages() {
        Long id = manager.create("alice", null).id();
        manager.append(id, "alice", user("短消息一"));
        manager.append(id, "alice", ai("短消息二"));

        List<ChatMessage> loaded = manager.loadChatMessages(id, "alice", false);

        assertThat(loaded).hasSize(2);
        verify(compressor, never()).compress(any(), anyInt());
    }

    @Test
    void snapshotAndPagingRespectLimitsAndOrder() {
        Long id = manager.create("alice", null).id();
        for (int i = 0; i < 6; i++) {
            manager.append(id, "alice", user("问题 " + i));
        }

        SessionVO snapshot = manager.snapshot(id, "alice", false, 2);
        assertThat(snapshot.messages()).hasSize(2);
        assertThat(snapshot.messages().get(1).seq()).isEqualTo(5);

        Map<String, Object> page = manager.pagedMessages(id, "alice", false, 0, 4);
        assertThat(page.get("total")).isEqualTo(6L);
        assertThat(page.get("pages")).isEqualTo(2);
        @SuppressWarnings("unchecked")
        List<SessionMessageVO> items = (List<SessionMessageVO>) page.get("items");
        assertThat(items).hasSize(4);
        assertThat(items.get(0).seq()).isZero();

        Map<String, Object> clamped = manager.pagedMessages(id, "alice", false, 0, 9999);
        assertThat(clamped.get("size")).isEqualTo(100);
    }

    @Test
    void archiveBlocksAppendAndSoftDeleteBlocksRead() {
        Long id = manager.create("alice", null).id();
        manager.append(id, "alice", user("归档前"));

        manager.archive(id, "alice", false);
        assertThatThrownBy(() -> manager.append(id, "alice", user("归档后")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已归档");

        manager.softDelete(id, "alice", false);
        assertThatThrownBy(() -> manager.snapshot(id, "alice", false, 10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("已删除");
    }

    @Test
    void clearMessagesResetsCounters() {
        Long id = manager.create("alice", null).id();
        manager.append(id, "alice", user("一"));
        manager.append(id, "alice", ai("二"));

        assertThat(manager.clearMessages(id, "alice", false)).isEqualTo(2);
        assertThat(messages.countBySessionId(id)).isZero();
        assertThat(sessions.findById(id).orElseThrow().getMessageCount()).isZero();
        assertThat(manager.loadChatMessages(id, "alice", false)).isEmpty();
    }

    @Test
    void listByUserReturnsOnlyOwnSessionsNewestFirst() {
        Long first = manager.create("alice", "会话一").id();
        manager.create("bob", "别人的会话");
        manager.append(first, "alice", user("更新活跃时间"));

        Map<String, Object> data = manager.listByUser("alice", 0, 10);

        assertThat(data.get("total")).isEqualTo(1L);
        assertThat((List<?>) data.get("items")).hasSize(1);
    }

    @Test
    void disabledSwitchRejectsPersistence() {
        properties.setEnabled(false);

        assertThatThrownBy(() -> manager.create("alice", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已关闭");
        assertThat(manager.isEnabled()).isFalse();
        assertThat((Boolean) manager.status().get("enabled")).isFalse();
    }

    @Test
    void appendSlidesExpireAt() {
        properties.setTtlSeconds(60);
        Long id = manager.create("alice", null).id();
        LocalDateTime first = sessions.findById(id).orElseThrow().getExpireAt();
        assertThat(first).isAfter(LocalDateTime.now().plusSeconds(30));

        manager.append(id, "alice", user("顺延过期时间"));

        LocalDateTime second = sessions.findById(id).orElseThrow().getExpireAt();
        assertThat(second).isAfter(first);
        assertThat(second).isAfter(LocalDateTime.now().plusSeconds(30));
    }

    @Test
    void statusExposesCounters() {
        Long id = manager.create("alice", null).id();
        manager.append(id, "alice", user("一"));

        Map<String, Object> status = manager.status();

        assertThat(status.get("totalSessions")).isEqualTo(1L);
        assertThat(status.get("created")).isEqualTo(1L);
        assertThat(status.get("appended")).isEqualTo(1L);
        assertThat(status.get("compressor")).isEqualTo("bridge-chat-model");
    }
}