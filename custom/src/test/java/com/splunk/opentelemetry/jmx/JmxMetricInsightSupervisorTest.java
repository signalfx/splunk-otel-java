/*
 * Copyright Splunk Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.splunk.opentelemetry.jmx;

import static io.opentelemetry.api.config.DeclarativeConfigProperties.empty;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import io.opentelemetry.api.config.DeclarativeConfigProperties;
import io.opentelemetry.instrumentation.testing.internal.AutoCleanupExtension;
import io.opentelemetry.javaagent.extension.instrumentation.internal.AgentDistributionConfig;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.declarativeconfig.DeclarativeConfiguration;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import java.io.ByteArrayInputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import javax.management.ObjectName;
import javax.management.StandardMBean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

class JmxMetricInsightSupervisorTest {
  private static final String RULES_YAML =
      """
      rules:
        - bean: splunk.test:type=SupervisedMonitor
          mapping:
            CallCount:
              metric: %s
              type: counter
              unit: "{call}"
      """;

  @RegisterExtension static final AutoCleanupExtension cleanup = AutoCleanupExtension.create();

  private final InMemoryMetricReader reader = InMemoryMetricReader.create();

  @BeforeEach
  void resetAgentConfig() {
    AgentDistributionConfig.resetForTest();
    cleanup.deferCleanup(AgentDistributionConfig::resetForTest);
  }

  @Test
  void supervisorReplacesJmxConfiguration() throws Exception {
    var sdk =
        OpenTelemetrySdk.builder()
            .setMeterProvider(SdkMeterProvider.builder().registerMetricReader(reader).build())
            .build();
    cleanup.deferCleanup(sdk);

    var server = ManagementFactory.getPlatformMBeanServer();
    var name = new ObjectName("splunk.test:type=SupervisedMonitor");
    server.registerMBean(new StandardMBean(() -> 7, CallMonitorMBean.class), name);
    cleanup.deferCleanup(() -> server.unregisterMBean(name));
    String metricFilterYaml =
        """
        metrics:
          included: [test.supervisor.*]
        """;
    var supervisor =
        new JmxMetricInsightSupervisor(
            new JmxMetricsService(sdk),
            config(defaultRuleWithMetric("test.supervisor.original") + metricFilterYaml));
    cleanup.deferCleanup(supervisor);

    supervisor.start();
    awaitMetric("test.supervisor.original");

    // The complete replacement drops the startup inclusion filter.
    supervisor.applyConfiguration(config(defaultRuleWithMetric("other.allowed")));
    awaitMetric("other.allowed");

    supervisor.applyConfiguration(empty());
    assertThat(metrics()).isEmpty();
  }

  @Test
  void closedSupervisorRejectsRemoteUpdates() throws Exception {
    var service = mock(JmxMetricsService.class);
    var supervisor = new JmxMetricInsightSupervisor(service, empty());
    cleanup.deferCleanup(supervisor);

    supervisor.close();

    assertThatThrownBy(() -> supervisor.applyConfiguration(empty()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("closed");
    verify(service).close();
    verifyNoMoreInteractions(service);
  }

  @Test
  void supervisorRetainsConfigurationWhenServiceRejectsUpdate() throws Exception {
    var startup = config("discovery: {delay: 1000}");
    var update = config("discovery: {delay: 2000}");
    var service = mock(JmxMetricsService.class);
    var rejection = new IllegalArgumentException("Invalid JMX configuration");
    doThrow(rejection).when(service).reconfigure(update);
    var supervisor = new JmxMetricInsightSupervisor(service, startup);
    cleanup.deferCleanup(supervisor);

    assertThatThrownBy(() -> supervisor.applyConfiguration(update)).isSameAs(rejection);

    supervisor.start();
    verify(service).start(startup);
  }

  private void awaitMetric(String name) {
    await()
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() ->
            assertThat(metrics())
                .singleElement()
                .satisfies(metric -> {
                  assertThat(metric.getName()).isEqualTo(name);
                  assertThat(metric.getLongSumData().getPoints())
                      .singleElement()
                      .satisfies(point -> assertThat(point.getValue()).isEqualTo(7));
                }));
  }

  private List<MetricData> metrics() {
    return reader.collectAllMetrics().stream()
        .filter(
            metric -> metric.getInstrumentationScopeInfo().getName().equals("io.opentelemetry.jmx"))
        .toList();
  }

  private static DeclarativeConfigProperties config(String yaml) {
    return DeclarativeConfiguration.toConfigProperties(
        new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
  }

  private static String defaultRuleWithMetric(String metricName) {
    return RULES_YAML.formatted(metricName);
  }

  public interface CallMonitorMBean {
    long getCallCount();
  }
}
