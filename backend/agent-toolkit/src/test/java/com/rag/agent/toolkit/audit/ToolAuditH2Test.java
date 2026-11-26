package com.rag.agent.toolkit.audit;

import com.rag.agent.toolkit.config.ToolProperties;
import com.rag.agent.toolkit.invoke.ToolRedactor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ContextConfiguration;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 审计查询真实 SQL 单测（P12 门禁④）：H2 内存库 + JPA Specification，
 * 覆盖按用户/工具/结果/时间范围过滤、分页收口、时间倒序、VO 脱敏。
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.ANY)
@ContextConfiguration(classes = ToolAuditH2Test.Config.class)
class ToolAuditH2Test {

    /** 最小 JPA 上下文（模块内没有 @SpringBootApplication，需显式声明）。 */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    @org.springframework.context.annotation.Import(com.rag.common.tenant.TenantHibernateConfiguration.class)
    @EntityScan(basePackageClasses = ToolAuditEntity.class)
    @EnableJpaRepositories(basePackageClasses = ToolAuditRepository.class)
    static class Config {
    }

    @Autowired
    private ToolAuditRepository repository;

    private ToolAuditService service;

    @BeforeEach
    void setUp() {
        ToolProperties properties = new ToolProperties();
        ToolRedactor redactor = new ToolRedactor(properties);
        ObjectProvider<ToolAuditRepository> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(repository);
        service = new ToolAuditService(provider, properties, redactor, Runnable::run);

        repository.deleteAll();
        repository.save(entity("alice", "daysBetween", true, "phone=13900001111", 1));
        repository.save(entity("alice", "queryDocument", false, "docId=157", 2));
        repository.save(entity("bob", "daysBetween", true, "docId=158", 3));
    }

    private static ToolAuditEntity entity(String user, String tool, boolean ok, String input, int minute) {
        ToolAuditEntity e = new ToolAuditEntity();
        e.setTraceId("t-" + user + "-" + minute);
        e.setToolName(tool);
        e.setUserId(user);
        e.setSuccess(ok);
        e.setInputSummary(input);
        e.setOutputSummary("ok");
        e.setLatencyMs(10);
        e.setCreateTime(LocalDateTime.of(2026, 1, 10, 12, minute));
        return e;
    }

    private static ToolAuditQuery query() {
        ToolAuditQuery q = new ToolAuditQuery();
        q.setPage(0);
        q.setSize(20);
        return q;
    }

    @SuppressWarnings("unchecked")
    private static List<ToolAuditVO> items(Map<String, Object> data) {
        return (List<ToolAuditVO>) data.get("items");
    }

    @Test
    void memberSeesOnlyOwnRowsSortedByTimeDesc() {
        Map<String, Object> data = service.search(query(), "bob", false);

        assertThat(data.get("total")).isEqualTo(1L);
        assertThat(items(data)).hasSize(1);
        assertThat(items(data).get(0).userId()).isEqualTo("bob");
    }

    @Test
    void adminSeesAllAndCanFilterByUser() {
        Map<String, Object> all = service.search(query(), "alice", true);
        assertThat(all.get("total")).isEqualTo(3L);

        ToolAuditQuery byUser = query();
        byUser.setUserId("alice");
        Map<String, Object> alice = service.search(byUser, "alice", true);
        assertThat(alice.get("total")).isEqualTo(2L);
        assertThat(items(alice)).allMatch(v -> "alice".equals(v.userId()));
        // 时间倒序：minute=2 在前
        assertThat(items(alice).get(0).toolName()).isEqualTo("queryDocument");
    }

    @Test
    void filtersByToolResultAndTimeRange() {
        ToolAuditQuery byTool = query();
        byTool.setToolName("daysBetween");
        assertThat(service.search(byTool, "alice", true).get("total")).isEqualTo(2L);

        ToolAuditQuery onlyFailed = query();
        onlyFailed.setSuccess(false);
        Map<String, Object> failed = service.search(onlyFailed, "alice", true);
        assertThat(failed.get("total")).isEqualTo(1L);
        assertThat(items(failed).get(0).success()).isFalse();

        ToolAuditQuery range = query();
        range.setFrom("2026-01-10");
        range.setTo("2026-01-10");
        assertThat(service.search(range, "alice", true).get("total")).isEqualTo(3L);

        ToolAuditQuery outside = query();
        outside.setFrom("2026-02-01");
        assertThat(service.search(outside, "alice", true).get("total")).isEqualTo(0L);
    }

    @Test
    void pageSizeIsClampedAndPagingWorks() {
        ToolAuditQuery big = query();
        big.setSize(9999);
        Map<String, Object> first = service.search(big, "alice", true);
        assertThat(first.get("size")).isEqualTo(100);
        assertThat(first.get("total")).isEqualTo(3L);

        ToolAuditQuery page1 = query();
        page1.setSize(2);
        page1.setPage(1);
        Map<String, Object> second = service.search(page1, "alice", true);
        assertThat(second.get("page")).isEqualTo(1);
        assertThat(second.get("pages")).isEqualTo(2);
        assertThat(items(second)).hasSize(1);
    }

    @Test
    void voIsMaskedOnReadEvenIfRawValueWasStored() {
        Map<String, Object> data = service.search(query(), "alice", true);

        ToolAuditVO alicePhone = items(data).stream()
                .filter(v -> v.toolName().equals("daysBetween") && "alice".equals(v.userId()))
                .findFirst().orElseThrow();
        assertThat(alicePhone.inputSummary()).contains("139****1111").doesNotContain("13900001111");
    }
@Test
    void filtersBySessionIdAndStillScopesMemberToOwnRows() {
        ToolAuditEntity bobInSession = entity("bob", "daysBetween", true, "docId=159", 4);
        bobInSession.setSessionId(42L);
        repository.save(bobInSession);
        ToolAuditEntity aliceInSession = entity("alice", "daysBetween", true, "docId=160", 5);
        aliceInSession.setSessionId(42L);
        repository.save(aliceInSession);

        ToolAuditQuery bySession = query();
        bySession.setSessionId(42L);
        Map<String, Object> adminView = service.search(bySession, "alice", true);
        assertThat(adminView.get("total")).isEqualTo(2L);
        assertThat(items(adminView)).allMatch(v -> Long.valueOf(42L).equals(v.sessionId()));

        Map<String, Object> bobView = service.search(bySession, "bob", false);
        assertThat(bobView.get("total")).isEqualTo(1L);
        assertThat(items(bobView)).allMatch(v -> "bob".equals(v.userId()));

        ToolAuditQuery wrongSession = query();
        wrongSession.setSessionId(999L);
        assertThat(service.search(wrongSession, "alice", true).get("total")).isEqualTo(0L);
    }
}
