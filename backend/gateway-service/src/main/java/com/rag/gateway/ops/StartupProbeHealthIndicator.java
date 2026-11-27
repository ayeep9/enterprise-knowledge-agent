package com.rag.gateway.ops;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * startup 探针：自检完成且通过才 UP；未完成/失败均 DOWN（容器不进入就绪）。
 */
@Component("startupProbe")
public class StartupProbeHealthIndicator implements HealthIndicator {

    private final StartupPreCheckService preCheck;
    private final DeployProperties props;

    public StartupProbeHealthIndicator(StartupPreCheckService preCheck, DeployProperties props) {
        this.preCheck = preCheck;
        this.props = props;
    }

    @Override
    public Health health() {
        if (!props.getStartupCheck().isEnabled()) {
            return Health.up().withDetail("startupCheck", "disabled").build();
        }
        if (!preCheck.isCompleted()) {
            return Health.down().withDetail("startupCheck", "running").build();
        }
        if (!preCheck.isReady()) {
            return Health.down().withDetail("startupCheck", "failed")
                    .withDetail("report", preCheck.status()).build();
        }
        return Health.up().withDetail("startupCheck", "passed")
                .withDetail("checkedAt", preCheck.status().get("checkedAt")).build();
    }
}
