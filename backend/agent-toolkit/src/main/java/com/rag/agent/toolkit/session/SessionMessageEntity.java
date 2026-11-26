package com.rag.agent.toolkit.session;

import org.hibernate.annotations.TenantId;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * ============================================================================
 * 会话消息实体 SessionMessageEntity（P13，表 agent_session_message）
 * ----------------------------------------------------------------------------
 * 一行 = 一条 LangChain4j ChatMessage 的 JSON 序列化（System/User/Ai/ToolExecution/
 * ToolResult 全类型无损，反序列化后结构一致），按 seq 升序即对话顺序。
 *
 * compressed=true 表示该行已被折叠进摘要（加载时跳过，不物理删除，保留溯源）。
 * role 冗余存储类型名，便于按类型过滤与排查（原始结构以 content JSON 为准）。
 * ============================================================================
 */
@Data
@Entity
@Table(name = "agent_session_message", indexes = {
        @Index(name = "idx_msg_session_seq", columnList = "session_id, seq"),
        @Index(name = "idx_msg_session_time", columnList = "session_id, created_at")
})
public class SessionMessageEntity {
    /** P30：所属租户（Hibernate @TenantId 自动过滤/回填，禁止跨租户 JOIN） */
    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 64)
    private String tenantId;


    /** 主键（自增）。 */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    /** 所属会话 ID。 */
    @Column(name = "session_id", nullable = false)
    private Long sessionId;

    /** 会话内顺序号（从 0 递增；摘要行复用被折叠首行的 seq）。 */
    @Column(name = "seq", nullable = false)
    private int seq;

    /** 消息类型名（SYSTEM/USER/AI/TOOL_EXECUTION_RESULT）。 */
    @Column(name = "role", nullable = false, length = 24)
    private String role;

    /**
     * ChatMessage JSON（LangChain4j 官方序列化格式）。
     * 用 @Lob 而非 columnDefinition：生产库由 Flyway 建为 MEDIUMTEXT（ddl-auto=none），
     * H2 单测由 Hibernate 生成 CLOB，两边都能容纳长文本。
     */
    @Lob
    @Column(name = "content", nullable = false)
    private String content;

    /** 内容字符数（压缩判定输入）。 */
    @Column(name = "char_count", nullable = false)
    private int charCount;

    /** 是否已被折叠进摘要。 */
    @Column(name = "compressed", nullable = false)
    private boolean compressed;

    /** 写入时间。 */
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
}
