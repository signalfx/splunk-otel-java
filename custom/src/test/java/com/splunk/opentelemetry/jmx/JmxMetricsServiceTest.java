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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;

import io.opentelemetry.api.config.DeclarativeConfigProperties;
import io.opentelemetry.instrumentation.testing.internal.AutoCleanupExtension;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.declarativeconfig.DeclarativeConfiguration;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import java.io.ByteArrayInputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import javax.management.ObjectName;
import javax.management.StandardMBean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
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
    sdk =
        OpenTelemetrySdk.builder()
            .setMeterProvider(SdkMeterProvider.builder().registerMetricReader(reader).build())
            .build();
    autoCleanup.deferCleanup(sdk);

    registerMBean(
        "splunk.test:type=DynamicCallMonitor", new StandardMBean(() -> 7, CallMonitorMBean.class));
  }

  @Test
  void restartsWithDifferentRulesAfterClose() throws Exception {
    // given
    var service = newService();
    service.start(inlineRules("test.metric.first"));
    awaitMetrics("test.metric.first");

    // when
    service.close();

    // then
    assertThat(jmxMetrics()).isEmpty();

    // when
    service.start(inlineRules("test.metric.second"));

    // then
    awaitMetrics("test.metric.second");
  }

  @ParameterizedTest
  @ValueSource(strings = {"rules: invalid", "rules: {}", "rules: [not-a-rule]"})
  void rejectsMalformedInlineRulesWithoutStoppingCollection(String yaml) {
    // given
    var service = newService();
    service.start(inlineRules("test.metric.original"));
    awaitMetrics("test.metric.original");
    var invalidRules = config(yaml);

    // when
    var failure = catchThrowable(() -> service.reconfigure(invalidRules));

    // then
    assertThat(failure)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("JMX rules must be a list of mappings");

    awaitMetrics("test.metric.original");
  }

  @Test
  void rejectsInvalidInlineRuleWithoutStoppingCollection() {
    // given
    var service = newService();
    service.start(inlineRules("test.metric.original"));
    awaitMetrics("test.metric.original");
    var invalidRules = config("rules: [{}]");

    // when
    var failure = catchThrowable(() -> service.reconfigure(invalidRules));

    // then
    assertThat(failure)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Invalid inline JMX rule")
        .hasCauseInstanceOf(IllegalArgumentException.class);
    awaitMetrics("test.metric.original");
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = "rules: [not-a-rule]")
  void rejectsMissingOrMalformedRuleFileWithoutStoppingCollection(String fileContents)
      throws Exception {
    // given
    Path rulesFile = tempDir.resolve("remote-rules.yaml");
    if (fileContents != null) {
      Files.writeString(rulesFile, fileContents);
    }
    var update =
        DeclarativeConfiguration.toConfigProperties(
            Map.of("config", List.of(rulesFile.toString())));
    var service = newService();
    service.start(inlineRules("test.metric.original"));
    awaitMetrics("test.metric.original");

    // when
    var failure = catchThrowable(() -> service.reconfigure(update));

    // then
    assertThat(failure)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Error while loading JMX configuration from " + rulesFile)
        .hasCauseInstanceOf(IllegalArgumentException.class);
    assertThat(jmxMetrics())
        .extracting(MetricData::getName)
        .containsExactly("test.metric.original");
  }

  @ParameterizedTest
  @ValueSource(strings = {"{}", "rules: []"})
  void clearsInlineRulesWhenReplacementContainsNone(String yaml) throws Exception {
    // given
    var service = newService();
    service.start(inlineRules("test.metric.original"));
    awaitMetrics("test.metric.original");

    // when
    service.reconfigure(config(yaml));

    // then
    assertThat(service.isRunning()).isTrue();
    assertThat(jmxMetrics()).isEmpty();
  }

  @Test
  void startsWithValidInlineRulesAfterSkippingAnInvalidMapping() {
    // given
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

    // when
    newService().start(rules);

    // then
    awaitMetrics("test.metric.valid");
    assertThat(jmxMetrics())
        .singleElement()
        .satisfies(metric ->
            assertThat(metric.getLongSumData().getPoints())
                .extracting(LongPointData::getValue)
                .containsExactly(7L));
  }

  @Test
  void startsWithBundledMetricsWhenInlineRulesNodeIsMalformed() throws Exception {
    // given
    registerMBean("splunk.test:type=BuiltIn", new StandardMBean(() -> 7, CallMonitorMBean.class));
    var malformedRules = config("rules: invalid");

    // when
    newService().start(malformedRules);

    // then
    awaitMetrics("test.jmx.builtin.metric");
  }

  @Test
  void loadsExternalAndInlineRulesDespiteMissingFile() throws Exception {
    // given
    Path missingFile = tempDir.resolve("missing.yaml");
    Path rulesFile = tempDir.resolve("valid.yaml");
    Files.writeString(rulesFile, RULES_YAML.formatted("test.metric.file"));

    var rules =
        config(
            RULES_YAML.formatted("test.metric.inline")
                + """
                config:
                  - '%s'
                  - '%s'
                """
                    .formatted(
                        missingFile.toString().replace("'", "''"),
                        rulesFile.toString().replace("'", "''")));

    // when
    newService().start(rules);

    // then
    awaitMetrics("test.metric.file", "test.metric.inline");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{}",
        """
        metrics:
          excluded: [tomcat.*]
          experimental:
            included: [tomcat.*]
        """
      })
  void collectsOnlyStableBundledMetrics(String yaml) throws Exception {
    // given
    registerMBean("splunk.test:type=BuiltIn", new StandardMBean(() -> 7, CallMonitorMBean.class));
    registerMBean(
        "Catalina:type=GlobalRequestProcessor,name=custom-test",
        new StandardMBean(() -> 7, TomcatMBean.class));

    // when
    newService().start(config(yaml));

    // then
    awaitMetrics("test.jmx.builtin.metric");
  }

  private static void registerMBean(String objectName, StandardMBean bean) throws Exception {
    var server = ManagementFactory.getPlatformMBeanServer();
    var name = new ObjectName(objectName);
    server.registerMBean(bean, name);
    autoCleanup.deferCleanup(() -> server.unregisterMBean(name));
  }

  private JmxMetricsService newService() {
    JmxMetricsService service = new JmxMetricsService(sdk);
    autoCleanup.deferCleanup(service);
    return service;
  }

  private void awaitMetrics(String... names) {
    await()
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() ->
            assertThat(jmxMetrics())
                .extracting(MetricData::getName)
                .containsExactlyInAnyOrder(names));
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

  private static DeclarativeConfigProperties inlineRules(String metricName) {
    return config(RULES_YAML.formatted(metricName));
  }

  public interface CallMonitorMBean {
    long getCallCount();
  }

  public interface TomcatMBean {
    long getrequestCount();
  }
}
