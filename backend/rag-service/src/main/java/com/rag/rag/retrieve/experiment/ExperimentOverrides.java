package com.rag.rag.retrieve.experiment;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ============================================================================
 * 实验在线覆盖 ExperimentOverrides（P22 交付物 7 的运行期状态）
 * ----------------------------------------------------------------------------
 * 管理接口 /update /stop /stop-all 需要「免重启立即生效」，但配置真源仍是 Nacos：
 * 本类只保存**进程内覆盖**（重启即失效），读取顺序为
 *   在线覆盖（本类） > Nacos/yml 的 ExperimentSpec 配置。
 *
 * 这样设计的原因（与 P21 融合策略接口一致）：若接口直接回写 Nacos，会与运维下一次
 * 推送互相覆盖；若接口只读，则门禁⑤「一键关闭全部实验」无法即时验证。
 * 因此接口写内存覆盖 + 审计留痕，Nacos 作为持久真源由运维/控制台落盘。
 * ============================================================================
 */
public class ExperimentOverrides {

    /** 单实验覆盖项（null 字段=不覆盖）。 */
    public record Override(Integer trafficPercent, Boolean enabled) {
    }

    private final Map<String, Override> overrides = new ConcurrentHashMap<>();

    private final AtomicBoolean stoppedAll = new AtomicBoolean(false);

    /**
     * 更新覆盖（部分字段）。
     *
     * @param expId          实验 ID
     * @param trafficPercent 新流量占比（null=不改）
     * @param enabled        新开关（null=不改）
     */
    public void update(String expId, Integer trafficPercent, Boolean enabled) {
        if (expId == null || expId.isBlank()) {
            return;
        }
        overrides.compute(expId.trim(), (k, old) -> new Override(
                trafficPercent != null ? trafficPercent : (old == null ? null : old.trafficPercent()),
                enabled != null ? enabled : (old == null ? null : old.enabled())));
    }

    /** 停用单实验（enabled=false）。 */
    public void stop(String expId) {
        update(expId, null, Boolean.FALSE);
    }

    /** 一键关闭全部实验（框架级旁路）。 */
    public void stopAll() {
        stoppedAll.set(true);
    }

    /** 是否已被一键关闭。 */
    public boolean isStoppedAll() {
        return stoppedAll.get();
    }

    /** 清空全部覆盖（恢复以 Nacos 为准；测试/运维复位用）。 */
    public void reset() {
        overrides.clear();
        stoppedAll.set(false);
    }

    /** 取覆盖的流量占比（无覆盖=null）。 */
    public Integer percentOf(String expId) {
        Override o = expId == null ? null : overrides.get(expId.trim());
        return o == null ? null : o.trafficPercent();
    }

    /** 取覆盖的开关（无覆盖=null）。 */
    public Boolean enabledOf(String expId) {
        Override o = expId == null ? null : overrides.get(expId.trim());
        return o == null ? null : o.enabled();
    }

    /** 当前覆盖快照（接口展示用）。 */
    public Map<String, Map<String, Object>> snapshot() {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        overrides.forEach((k, v) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("trafficPercent", v.trafficPercent());
            row.put("enabled", v.enabled());
            out.put(k, row);
        });
        return out;
    }
}
