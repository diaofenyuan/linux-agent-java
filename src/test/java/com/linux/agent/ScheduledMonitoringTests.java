package com.linux.agent;

import com.linux.agent.service.MonitoringService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(properties = {
        "ops-agent.monitor.enabled=true",
        "ops-agent.monitor.initial-delay-ms=0",
        "ops-agent.monitor.interval-ms=100"
})
@DirtiesContext
class ScheduledMonitoringTests {

    @TempDir
    static Path dataDir;

    @Autowired
    private MonitoringService monitoring;

    @DynamicPropertySource
    static void dataProperties(DynamicPropertyRegistry registry) {
        registry.add("ops-agent.data-dir", () -> dataDir.toString());
    }

    @Test
    void scheduledCapturePersistsMetricsAndEvaluatesAlerts() {
        String metric = "disk.usage_percent_max";
        monitoring.saveRules(Map.of("rule", Map.of(
                "id", "scheduled-disk", "metric", metric, "threshold", 0)));

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(monitoring.latest()).containsKey("metrics");
            assertThat(monitoring.history(null, metric, 2)).hasSize(2);
            assertThat(monitoring.alerts(null)).singleElement()
                    .satisfies(alert -> {
                        assertThat(alert.ruleId).isEqualTo("scheduled-disk");
                        assertThat(alert.status).isEqualTo("active");
                    });
        });
    }
}
