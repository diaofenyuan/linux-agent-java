package com.linux.agent.monitor;

import com.linux.agent.service.MonitoringService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "ops-agent.monitor", name = "enabled", havingValue = "true", matchIfMissing = true)
class ScheduledMonitoring {

    private static final Logger log = LoggerFactory.getLogger(ScheduledMonitoring.class);

    private final MonitoringService monitoringService;

    ScheduledMonitoring(MonitoringService monitoringService) {
        this.monitoringService = monitoringService;
    }

    @Scheduled(fixedDelayString = "${ops-agent.monitor.interval-ms:60000}",
            initialDelayString = "${ops-agent.monitor.initial-delay-ms:15000}")
    void capture() {
        var result = monitoringService.captureAndEvaluate();
        log.debug("scheduled metrics capture finished, alerts_fired={}", result.get("alerts_fired"));
    }
}
