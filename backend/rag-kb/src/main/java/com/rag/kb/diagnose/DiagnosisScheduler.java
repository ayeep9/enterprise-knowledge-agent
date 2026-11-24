package com.rag.kb.diagnose;

import com.rag.kb.diagnose.config.DiagnoseProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * ============================================================================
 * 诊断调度器 DiagnosisScheduler（P25 门禁① 异步）
 * ----------------------------------------------------------------------------
 * 独立调度线程执行，与问答/反馈线程完全解耦；开关关闭直接跳轮。
 * fixed-delay / initial-delay 属于注册期参数（改后需重启），其余阈值全部热生效。
 * ============================================================================
 */
@Slf4j
public class DiagnosisScheduler {

    private final DiagnosisEngine engine;

    private final DiagnoseProperties properties;

    public DiagnosisScheduler(DiagnosisEngine engine, DiagnoseProperties properties) {
        this.engine = engine;
        this.properties = properties;
    }

    /** 调度入口：异常绝不打穿调度线程。 */
    @Scheduled(fixedDelayString = "${rag.diagnose.fixed-delay-ms:300000}",
            initialDelayString = "${rag.diagnose.initial-delay-ms:60000}")
    public void scheduled() {
        if (!properties.isEnabled()) {
            log.debug("[Diagnose] 诊断总开关关闭，跳过本轮");
            return;
        }
        try {
            engine.runOnce(null);
        } catch (Throwable e) {
            log.warn("[Diagnose] 调度轮次异常（不影响下轮）: {}", e.toString());
        }
    }
}
