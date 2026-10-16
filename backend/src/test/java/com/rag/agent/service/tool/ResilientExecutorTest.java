package com.rag.agent.service.tool;

import com.rag.agent.config.ToolProperties;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P2 项6：ResilientExecutor 重试路径单测。
 * 覆盖：只读工具瞬态失败重试成功 / 删除类工具（readOnly=false）绝不重试。
 */
class ResilientExecutorTest {

    /**
     * 构造带零退避的执行器（测试不真等）。
     *
     * @return ResilientExecutor
     */
    private ResilientExecutor executor(int maxAttempts) {
        ToolProperties p = new ToolProperties();
        p.setRetryMaxAttempts(maxAttempts);
        p.setRetryBackoffMs(0);
        return new ResilientExecutor(p);
    }

    @Test
    void readOnly_transientFailure_retriesThenSucceeds() {
        ResilientExecutor exec = executor(3); // 最多 3 次
        AtomicInteger calls = new AtomicInteger();
        String out = exec.execute("weather", true, () -> {
            int n = calls.incrementAndGet();
            if (n < 3) {
                throw new RuntimeException("瞬态网络抖动 #" + n);
            }
            return "ok";
        });
        assertEquals("ok", out);
        assertEquals(3, calls.get(), "前两次瞬态失败应重试，共 3 次调用");
    }

    @Test
    void readOnly_exhaustsAttempts_propagatesLastError() {
        ResilientExecutor exec = executor(2);
        AtomicInteger calls = new AtomicInteger();
        assertThrows(RuntimeException.class, () -> exec.execute("embedding", true, () -> {
            calls.incrementAndGet();
            throw new RuntimeException("一直失败");
        }));
        assertEquals(2, calls.get(), "达到 maxAttempts=2 即停止，不应无限重试");
    }

    @Test
    void deleteTool_notRetryable_callsOnlyOnce() {
        ResilientExecutor exec = executor(3); // 即便配了 3 次，删除也只用 1 次
        AtomicInteger calls = new AtomicInteger();
        RuntimeException boom = new RuntimeException("删除到一半失败");
        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> exec.execute("delete_doc", false, () -> {
                    calls.incrementAndGet();
                    throw boom;
                }));
        assertEquals(1, calls.get(), "删除类工具绝不重试，只调用一次");
        assertTrue(ex == boom, "失败原样向上抛出");
    }
}
