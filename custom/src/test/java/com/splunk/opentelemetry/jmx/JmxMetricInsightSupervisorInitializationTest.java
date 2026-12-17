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

import static com.splunk.opentelemetry.testing.declarativeconfig.DeclarativeConfigTestUtil.createAutoConfiguredSdk;
import static io.opentelemetry.sdk.autoconfigure.AutoConfigureUtil.getConfigProvider;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import io.opentelemetry.api.config.DeclarativeConfigProperties;
import io.opentelemetry.instrumentation.config.bridge.DeclarativeConfigBridge;
import io.opentelemetry.instrumentation.testing.internal.AutoCleanupExtension;
import io.opentelemetry.instrumentation.testing.provider.TestMetricExporterComponentProvider;
import io.opentelemetry.javaagent.extension.instrumentation.internal.AgentDistributionConfig;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.declarativeconfig.DeclarativeConfiguration;
import io.opentelemetry.sdk.autoconfigure.spi.internal.DefaultConfigProperties;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricExporter;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.stream.Stream;
import javax.management.ObjectName;
import javax.management.StandardMBean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class JmxMetricInsightSupervisorInitializationTest {

  @RegisterExtension static final AutoCleanupExtension cleanup = AutoCleanupExtension.create();

  @TempDir Path tempDir;

  @BeforeEach
  void resetAgentConfig() {
    AgentDistributionConfig.resetForTest();
    cleanup.deferCleanup(AgentDistributionConfig::resetForTest);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "disabled: [jmx]",
        "default_enabled: false",
        """
        enabled: [jmx]
        disabled: [jmx]
        """
      })
  void disabledJmxRejectsRemoteUpdates_declarativeConfiguration(String agentInstrumentationConfig)
      throws Exception {
    // given
    var sdk = createSdkWithInstrumentation(agentInstrumentationConfig);
    var startup = getConfigProvider(sdk).getInstrumentationConfig("jmx");
    var service = mock(JmxMetricsService.class);
    var supervisor = JmxMetricInsightSupervisor.initialize(service, startup);
    cleanup.deferCleanup(supervisor);

    // when
    supervisor.start();
    var failures =
        Stream.of(startup, remoteConfig(), DeclarativeConfigProperties.empty())
            .map(update -> catchThrowable(() -> supervisor.applyConfiguration(update)))
            .toList();

    // then
    assertThat(supervisor.isEnabled()).isFalse();
    assertThat(failures)
        .allSatisfy(failure ->
            assertThat(failure)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("JMX instrumentation was disabled at agent startup"));
    verifyNoInteractions(service);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"otel.instrumentation.jmx.enabled", "otel.instrumentation.common.default-enabled"})
  void disabledJmxRejectsRemoteUpdates_propertyConfiguration(String property) throws Exception {
    // given
    var properties =
        DefaultConfigProperties.createFromMap(
            Map.of(property, "false", "otel.jmx.discovery.delay", "2s"));
    AgentDistributionConfig.set(AgentDistributionConfig.fromConfigProperties(properties));
    var startup =
        DeclarativeConfigBridge.createInstrumentationConfig(properties)
            .getInstrumentationConfig("jmx");
    var service = mock(JmxMetricsService.class);
    var supervisor = JmxMetricInsightSupervisor.initialize(service, startup);
    cleanup.deferCleanup(supervisor);

    // when
    supervisor.start();
    var failures =
        Stream.of(startup, remoteConfig(), DeclarativeConfigProperties.empty())
            .map(update -> catchThrowable(() -> supervisor.applyConfiguration(update)))
            .toList();

    // then
    assertThat(JmxMetricInsightSupervisor.getInstance()).isSameAs(supervisor);
    assertThat(supervisor.isEnabled()).isFalse();
    assertThat(failures)
        .allSatisfy(failure ->
            assertThat(failure)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("JMX instrumentation was disabled at agent startup"));
    verifyNoInteractions(service);
  }

  @Test
  void optedInJmxMetricsAreCollected() throws Exception {
    // given
    var server = ManagementFactory.getPlatformMBeanServer();
    var name = new ObjectName("Catalina:type=GlobalRequestProcessor,name=supervisor-test");
    server.registerMBean(new StandardMBean(() -> 7, RequestProcessorMBean.class), name);
    cleanup.deferCleanup(() -> server.unregisterMBean(name));
    var exporter = InMemoryMetricExporter.create();
    TestMetricExporterComponentProvider.setMetricExporter(exporter);
    cleanup.deferCleanup(() -> TestMetricExporterComponentProvider.setMetricExporter(null));

    var sdk =
        createAutoConfiguredSdk(
            """
            file_format: "1.2"
            meter_provider:
              readers:
                - periodic:
                    interval: 100
                    exporter:
                      test:
            instrumentation/development:
              java:
                jmx:
                  discovery:
                    delay: 1000
                  metrics:
                    experimental:
                      included: [tomcat.request.count]
            """,
            tempDir,
            cleanup);
    var startup = getConfigProvider(sdk).getInstrumentationConfig("jmx");
    var service = new JmxMetricsService(sdk.getOpenTelemetrySdk());

    try (var supervisor = new JmxMetricInsightSupervisor(service, startup)) {
      // when
      supervisor.start();

      // then
      await()
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(() ->
              assertThat(exporter.getFinishedMetricItems())
                  .extracting(MetricData::getName)
                  .contains("tomcat.request.count"));
    }
  }

  private AutoConfiguredOpenTelemetrySdk createSdkWithInstrumentation(
      String agentInstrumentationConfig) throws IOException {
    return createAutoConfiguredSdk(
        """
        file_format: "1.2"
        instrumentation/development:
          java:
            jmx:
              discovery:
                delay: 1000
        distribution:
          javaagent:
            instrumentation:
        %s
        """
            .formatted(agentInstrumentationConfig.indent(6)),
        tempDir,
        cleanup);
  }

  private static DeclarativeConfigProperties remoteConfig() {
    return DeclarativeConfiguration.toConfigProperties(Map.of("discovery", Map.of("delay", 2000L)));
  }

  public interface RequestProcessorMBean {
    long getrequestCount();
  }
}
