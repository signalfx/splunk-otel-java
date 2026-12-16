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

import io.opentelemetry.api.config.DeclarativeConfigProperties;
import io.opentelemetry.instrumentation.testing.internal.AutoCleanupExtension;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.declarativeconfig.DeclarativeConfiguration;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import java.io.ByteArrayInputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import javax.management.ObjectName;
import javax.management.StandardMBean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class JmxMetricsServiceTest {
  private static final String RULES_YAML =
      """
      rules:
        - bean: splunk.test:type=DynamicCallMonitor
          mapping:
            CallCount:
              metric: %s
              type: counter
              unit: "{call}"
      """;

  @RegisterExtension static final AutoCleanupExtension autoCleanup = AutoCleanupExtension.create();

  private final InMemoryMetricReader reader = InMemoryMetricReader.create();
  private OpenTelemetrySdk sdk;

  @TempDir Path tempDir;

  @BeforeEach
  void setUp() throws Exception {
    // No agent lifecycle, declarative SDK startup, or global configuration is required.
    sdk =
        OpenTelemetrySdk.builder()
            .setMeterProvider(SdkMeterProvider.builder().registerMetricReader(reader).build())
            .build();
    autoCleanup.deferCleanup(sdk);

    var server = ManagementFactory.getPlatformMBeanServer();
    var name = new ObjectName("splunk.test:type=DynamicCallMonitor");
    server.registerMBean(new StandardMBean(() -> 7, CallMonitorMBean.class), name);
    autoCleanup.deferCleanup(() -> server.unregisterMBean(name));
  }

  @Test
  void startsAfterSdkCreationAndCanRestartWithDifferentRules() throws Exception {
    JmxMetricsService service = newService();
    service.start(empty());
    service.close();

    var firstRules = config(defaultRuleWithMetric("test.metric.first"));
    service.start(firstRules);
    awaitMetric("test.metric.first");

    service.close();
    assertThat(jmxMetrics()).isEmpty();

    service.start(config(defaultRuleWithMetric("test.metric.second")));
    awaitMetric("test.metric.second");
    assertThat(jmxMetrics()).extracting(MetricData::getName).containsExactly("test.metric.second");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "rules: invalid",
        "rules: true",
        "rules: 42",
        "rules: 0.5",
        "rules: {}",
        "rules: [not-a-rule]",
        "rules: [true]",
        "rules: [42]",
        "rules: [0.5]"
      })
  void rejectsMalformedInlineRulesWithoutStoppingCollection(String yaml) {
    JmxMetricsService service = newService();
    service.start(config(defaultRuleWithMetric("test.metric.original")));
    awaitMetric("test.metric.original");
    var invalidRules = config(yaml);

    assertThatThrownBy(() -> service.reconfigure(invalidRules))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("JMX rules must be a list of mappings");

    awaitMetric("test.metric.original");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "rules: [{}]",
        "rules: [{bean: 'splunk.test:type=DynamicCallMonitor', mapping: invalid}]",
        """
        rules:
          - bean: splunk.test:type=DynamicCallMonitor
            mapping:
              CallCount:
                metric: test.metric.invalid
                type: invalid
        """
      })
  void rejectsInvalidInlineRuleMappingsWithoutStoppingCollection(String yaml) throws Exception {
    JmxMetricsService service = newService();
    service.start(config(defaultRuleWithMetric("test.metric.original")));
    awaitMetric("test.metric.original");
    var invalidRules = config(yaml);

    assertThatThrownBy(() -> service.reconfigure(invalidRules))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Invalid inline JMX rule")
        .hasCauseInstanceOf(IllegalArgumentException.class);
    awaitMetric("test.metric.original");

    service.reconfigure(config(defaultRuleWithMetric("test.metric.corrected")));
    awaitMetric("test.metric.corrected");
  }

  @ParameterizedTest
  @ValueSource(strings = {"{}", "rules:", "rules: []"})
  void acceptsConfigurationWithoutInlineRules(String yaml) throws Exception {
    JmxMetricsService service = newService();
    service.start(config(defaultRuleWithMetric("test.metric.original")));
    awaitMetric("test.metric.original");

    service.reconfigure(config(yaml));

    assertThat(service.isRunning()).isTrue();
    assertThat(jmxMetrics()).isEmpty();
  }

  @Test
  void startsWithValidInlineRulesAfterSkippingAnInvalidMapping() {
    var rules =
        config(
            """
            rules:
              - {}
              - bean: splunk.test:type=DynamicCallMonitor
                mapping:
                  CallCount:
                    metric: test.metric.valid
                    type: counter
                    unit: "{call}"
            """);

    newService().start(rules);

    awaitMetric("test.metric.valid");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        """
        metrics: {included: [test.jmx.builtin.metric]}
        rules: {}
        """,
        """
        metrics: {included: [test.jmx.builtin.metric]}
        rules: invalid
        """
      })
  void startsWithBundledMetricsWhenInlineRulesNodeIsMalformed(String yaml) throws Exception {
    var server = ManagementFactory.getPlatformMBeanServer();
    var name = new ObjectName("splunk.test:type=BuiltIn");
    server.registerMBean(new StandardMBean(() -> 7, CallMonitorMBean.class), name);
    autoCleanup.deferCleanup(() -> server.unregisterMBean(name));

    newService().start(config(yaml));

    awaitMetric("test.jmx.builtin.metric");
  }

  @Test
  void loadsExternalAndInlineRulesWhileSkippingBadFiles() throws Exception {
    Path missing = tempDir.resolve("missing.yaml");
    Path valid = tempDir.resolve("valid.yaml");
    Path invalid = tempDir.resolve("invalid.yaml");
    Files.writeString(valid, defaultRuleWithMetric("test.metric.file"));
    Files.writeString(invalid, "rules: [not-a-rule]");

    var rules =
        config(
            """
            rules:
              - bean: splunk.test:type=DynamicCallMonitor
                mapping:
                  CallCount:
                    metric: test.metric.inline
                    type: counter
                    unit: "{call}"
            config:
              - '%s'
              - '%s'
              - '%s'
            """
                .formatted(
                    missing.toString().replace("'", "''"),
                    invalid.toString().replace("'", "''"),
                    valid.toString().replace("'", "''")));

    newService().start(rules);

    await()
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() ->
            assertThat(jmxMetrics())
                .extracting(MetricData::getName)
                .containsExactlyInAnyOrder("test.metric.file", "test.metric.inline"));
  }

  @Test
  void matchesUpstreamStableDefaultsAndExperimentalOptIn() throws Exception {
    var server = ManagementFactory.getPlatformMBeanServer();
    var stable = new ObjectName("splunk.test:type=BuiltIn");
    var unstable = new ObjectName("Catalina:type=GlobalRequestProcessor,name=custom-test");
    server.registerMBean(new StandardMBean(() -> 7, CallMonitorMBean.class), stable);
    server.registerMBean(new StandardMBean(() -> 7, TomcatMBean.class), unstable);
    autoCleanup.deferCleanup(() -> server.unregisterMBean(stable));
    autoCleanup.deferCleanup(() -> server.unregisterMBean(unstable));
    JmxMetricsService service = newService();

    service.start(empty());
    awaitMetric("test.jmx.builtin.metric");
    // JVM rules are excluded and experimental metrics are not collected by default.
    assertThat(jmxMetrics())
        .extracting(MetricData::getName)
        .containsExactly("test.jmx.builtin.metric");

    service.close();
    service.start(
        config(
            """
            metrics:
              experimental:
                included: [tomcat.request.count]
            """));
    await()
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() ->
            assertThat(jmxMetrics())
                .extracting(MetricData::getName)
                .containsExactlyInAnyOrder("test.jmx.builtin.metric", "tomcat.request.count"));

    service.close();
    service.start(
        config(
            """
            metrics:
              experimental:
                included: [tomcat.*]
              excluded: [tomcat.*]
            """));
    awaitMetric("test.jmx.builtin.metric");
  }

  private JmxMetricsService newService() {
    JmxMetricsService service = new JmxMetricsService(sdk);
    autoCleanup.deferCleanup(service);
    return service;
  }

  private void awaitMetric(String name) {
    await()
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() ->
            assertThat(jmxMetrics())
                .singleElement()
                .satisfies(metric -> {
                  assertThat(metric.getName()).isEqualTo(name);
                  assertThat(metric.getLongSumData().getPoints())
                      .singleElement()
                      .satisfies(point -> assertThat(point.getValue()).isEqualTo(7));
                }));
  }

  private List<MetricData> jmxMetrics() {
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

  public interface TomcatMBean {
    long getrequestCount();
  }
}
