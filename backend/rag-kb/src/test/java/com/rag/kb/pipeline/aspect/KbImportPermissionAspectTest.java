package com.rag.kb.pipeline.aspect;

import com.rag.common.context.UserContext;
import com.rag.kb.entity.KbImportTaskEntity;
import com.rag.kb.pipeline.KbAccessDeniedException;
import com.rag.kb.repository.KbImportTaskRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P17 权限切面单测（门禁④）：按参数名取 kbId/taskId 校验归属，越权阻断目标方法。
 */
class KbImportPermissionAspectTest {

    /** 模拟被拦截的业务对象。 */
    static class Target {
        @RequireKbOwner("kbId")
        public String upload(String kbId, String title) {
            return "uploaded:" + kbId;
        }

        @RequireKbOwner("taskId")
        public String retry(Long taskId) {
            return "retried:" + taskId;
        }

        public String plain(String kbId) {
            return "plain:" + kbId;
        }
    }

    private KbSpaceGuard guard;
    private KbImportTaskRepository taskRepository;
    private Target proxy;

    @BeforeEach
    void setUp() {
        guard = mock(KbSpaceGuard.class);
        taskRepository = mock(KbImportTaskRepository.class);
        KbImportPermissionAspect aspect = new KbImportPermissionAspect(guard, taskRepository);
        AspectJProxyFactory factory = new AspectJProxyFactory(new Target());
        factory.addAspect(aspect);
        proxy = factory.getProxy();
        UserContext.set("alice");
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    @DisplayName("@RequireKbOwner(\"kbId\")：按参数名取 kbId 交给守卫校验")
    void uploadChecksKbId() {
        assertEquals("uploaded:kb-bob", proxy.upload("kb-bob", "t"));
        verify(guard).ensureAccess("kb-bob", "alice", null);
    }

    @Test
    @DisplayName("守卫拒绝时目标方法不执行")
    void deniedBlocksTarget() {
        doThrow(new KbAccessDeniedException("仅空间所有者或管理员可操作该知识库"))
                .when(guard).ensureAccess(eq("kb-bob"), anyString(), any());

        assertThrows(KbAccessDeniedException.class, () -> proxy.upload("kb-bob", "t"));
    }

    @Test
    @DisplayName("@RequireKbOwner(\"taskId\")：先加载任务再校验 owner")
    void retryChecksTaskOwner() {
        KbImportTaskEntity task = new KbImportTaskEntity();
        task.setId(9L);
        task.setKbId("kb-bob");
        task.setOwnerId("bob");
        task.setTraceId("t-9");
        when(taskRepository.findById(9L)).thenReturn(Optional.of(task));

        assertEquals("retried:9", proxy.retry(9L));
        verify(guard).ensureTaskOwner("bob", "alice", "t-9", 9L, "kb-bob");
    }

    @Test
    @DisplayName("未标注注解的方法不被拦截")
    void plainMethodNotIntercepted() {
        assertEquals("plain:kb-bob", proxy.plain("kb-bob"));
        verify(guard, never()).ensureAccess(any(), any(), any());
    }

    @Test
    @DisplayName("任务不存在 → 业务异常（不进入目标方法）")
    void missingTaskFailsFast() {
        when(taskRepository.findById(404L)).thenReturn(Optional.empty());
        assertThrows(com.rag.common.BizException.class, () -> proxy.retry(404L));
        verify(guard, never()).ensureTaskOwner(anyString(), anyString(), any(), anyLong(), anyString());
    }
}
