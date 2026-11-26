package com.rag.agent.modelpool;

import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ============================================================================
 * 单机模型熔断器 ModelCircuitBreaker（P28 交付物 3）
 * ----------------------------------------------------------------------------
 * 粒度：(engine, modelId) —— 同一模型在两套引擎各自独立熔断（门禁②）。
 * 判定：
 *   1. 连续失败达到 failure-threshold → OPEN（保持 open-seconds）；
 *   2. 或滑动窗口样本足够且失败率达到 failure-rate-threshold → OPEN；
 *   3. OPEN 到期 → HALF_OPEN，放行探测；half-open-probes 次连续成功 → CLOSED，
 *      任意一次失败 → 立即回到 OPEN；
 *   4. 调用耗时超过 timeout-ms 也按失败计（超时阈值，硬约束 4）。
 * 状态迁移发布 {@link ModelCircuitEvent}，供审计/P25 告警工单消费。
 * ============================================================================
 */
@Slf4j
@Component
public class ModelCircuitBreaker {

    /** 熔断状态。 */
    public enum State {
        /** 闭合：正常放行。 */
        CLOSED,
        /** 半开：限量探测。 */
        HALF_OPEN,
        /** 打开：拒绝调用。 */
        OPEN
    }

    private final ModelRouteSettings settings;

    private final ObjectProvider<ApplicationEventPublisher> publisherProvider;

    /** key = engine + "|" + modelId。 */
    private final Map<String, BreakerState> states = new ConcurrentHashMap<>();

    public ModelCircuitBreaker(ModelRouteSettings settings,
                               ObjectProvider<ApplicationEventPublisher> publisherProvider) {
        this.settings = settings;
        this.publisherProvider = publisherProvider;
    }

    /**
     * 是否允许本次调用。
     *
     * @param engine  引擎名
     * @param modelId 模型 id
     * @return true = 放行（半开期也放行探测）
     */
    public boolean allowRequest(String engine, String modelId) {
        BreakerState st = stateOf(engine, modelId);
        synchronized (st) {
            if (st.state == State.OPEN) {
                if (System.currentTimeMillis() >= st.openUntil) {
                    transition(engine, modelId, st, State.HALF_OPEN, "半开探测");
                    return true;
                }
                return false;
            }
            return true;
        }
    }

    /**
     * 记录成功。
     *
     * @param engine  引擎名
     * @param modelId 模型 id
     */
    public void onSuccess(String engine, String modelId) {
        BreakerState st = stateOf(engine, modelId);
        synchronized (st) {
            st.window.addLast(Boolean.TRUE);
            trim(st);
            st.consecutiveFailures = 0;
            if (st.state == State.HALF_OPEN) {
                st.halfOpenSuccesses++;
                int probes = Math.max(1, settings.breaker().getHalfOpenProbes());
                if (st.halfOpenSuccesses >= probes) {
                    transition(engine, modelId, st, State.CLOSED, "探测成功恢复");
                }
            }
        }
    }

    /**
     * 记录失败，必要时打开熔断。
     *
     * @param engine  引擎名
     * @param modelId 模型 id
     * @param reason  失败原因（异常信息/超时）
     */
    public void onFailure(String engine, String modelId, String reason) {
        BreakerState st = stateOf(engine, modelId);
        ModelPoolProperties.Breaker conf = settings.breaker();
        synchronized (st) {
            st.window.addLast(Boolean.FALSE);
            trim(st);
            st.consecutiveFailures++;
            st.lastError = reason;
            if (st.state == State.HALF_OPEN) {
                transition(engine, modelId, st, State.OPEN, "半开探测失败: " + reason);
                return;
            }
            if (st.state == State.OPEN) {
                return;
            }
            boolean consecutive = st.consecutiveFailures >= Math.max(1, conf.getFailureThreshold());
            boolean rate = false;
            if (st.window.size() >= Math.max(2, conf.getWindowSize() / 2)) {
                long failures = st.window.stream().filter(v -> !v).count();
                rate = (double) failures / st.window.size() >= conf.getFailureRateThreshold();
            }
            if (consecutive || rate) {
                transition(engine, modelId, st, State.OPEN,
                        consecutive ? "连续失败 " + st.consecutiveFailures + " 次" : "窗口失败率超阈值");
            }
        }
    }

    /**
     * 当前状态。
     *
     * @param engine  引擎名
     * @param modelId 模型 id
     * @return 状态
     */
    public State state(String engine, String modelId) {
        BreakerState st = stateOf(engine, modelId);
        synchronized (st) {
            if (st.state == State.OPEN && System.currentTimeMillis() >= st.openUntil) {
                transition(engine, modelId, st, State.HALF_OPEN, "半开探测");
            }
            return st.state;
        }
    }

    /**
     * 状态数值（Gauge 用）：0=CLOSED，1=HALF_OPEN，2=OPEN。
     *
     * @param engine  引擎名
     * @param modelId 模型 id
     * @return 数值状态
     */
    public int stateCode(String engine, String modelId) {
        return switch (state(engine, modelId)) {
            case CLOSED -> 0;
            case HALF_OPEN -> 1;
            case OPEN -> 2;
        };
    }

    /**
     * 状态快照（运维接口用）。
     *
     * @param engine  引擎名
     * @param modelId 模型 id
     * @return {state, consecutiveFailures, windowSamples, failureRate, lastError, openRemainMs}
     */
    public Map<String, Object> snapshot(String engine, String modelId) {
        BreakerState st = stateOf(engine, modelId);
        synchronized (st) {
            long failures = st.window.stream().filter(v -> !v).count();
            double rate = st.window.isEmpty() ? 0d : (double) failures / st.window.size();
            return Map.of(
                    "state", st.state.name(),
                    "consecutiveFailures", st.consecutiveFailures,
                    "windowSamples", st.window.size(),
                    "failureRate", Math.round(rate * 1000d) / 1000d,
                    "lastError", st.lastError == null ? "" : st.lastError,
                    "openRemainMs", Math.max(0L, st.openUntil - System.currentTimeMillis()));
        }
    }

    /** 状态迁移 + 事件发布 + 审计日志。 */
    private void transition(String engine, String modelId, BreakerState st, State next, String reason) {
        st.state = next;
        String traceId = MDC.get("traceId");
        if (next == State.CLOSED) {
            st.consecutiveFailures = 0;
            st.halfOpenSuccesses = 0;
            st.openUntil = 0L;
        } else if (next == State.OPEN) {
            st.openUntil = System.currentTimeMillis() + Math.max(1, settings.breaker().getOpenSeconds()) * 1000L;
            st.halfOpenSuccesses = 0;
        } else if (next == State.HALF_OPEN) {
            st.halfOpenSuccesses = 0;
        }
        log.warn("[ModelCircuit] engine={} model={} state={} reason={} traceId={}",
                engine, modelId, next, reason, traceId);
        ApplicationEventPublisher publisher = publisherProvider.getIfAvailable();
        if (publisher != null) {
            publisher.publishEvent(new ModelCircuitEvent(engine, modelId, next.name(), reason,
                    traceId, System.currentTimeMillis()));
        }
    }

    private BreakerState stateOf(String engine, String modelId) {
        String key = engine + "|" + modelId;
        return states.computeIfAbsent(key, k -> new BreakerState());
    }

    private void trim(BreakerState st) {
        int size = Math.max(2, settings.breaker().getWindowSize());
        while (st.window.size() > size) {
            st.window.removeFirst();
        }
    }

    /** 单模型状态容器。 */
    private static final class BreakerState {
        private final Deque<Boolean> window = new ArrayDeque<>();
        private int consecutiveFailures;
        private State state = State.CLOSED;
        private long openUntil;
        private int halfOpenSuccesses;
        private String lastError;
    }
}
