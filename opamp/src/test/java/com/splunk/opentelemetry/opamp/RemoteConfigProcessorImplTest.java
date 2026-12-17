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

package com.splunk.opentelemetry.opamp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.splunk.opentelemetry.jmx.JmxMetricInsightSupervisor;
import com.splunk.opentelemetry.opamp.effectiveconfig.EffectiveConfigReporter;
import com.splunk.opentelemetry.profiler.ProfilerConfiguration;
import com.splunk.opentelemetry.profiler.ProfilingSupervisor;
import com.splunk.opentelemetry.profiler.snapshot.SnapshotProfilingConfiguration;
import com.splunk.opentelemetry.profiler.snapshot.SnapshotProfilingSupervisor;
import io.opentelemetry.api.config.DeclarativeConfigProperties;
import io.opentelemetry.instrumentation.testing.internal.AutoCleanupExtension;
import io.opentelemetry.javaagent.extension.instrumentation.internal.AgentDistributionConfig;
import io.opentelemetry.opamp.client.OpampClient;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import javax.management.ObjectName;
import javax.management.StandardMBean;
import okio.ByteString;
import opamp.proto.AgentConfigFile;
import opamp.proto.AgentConfigMap;
import opamp.proto.AgentRemoteConfig;
import opamp.proto.RemoteConfigStatus;
import opamp.proto.RemoteConfigStatuses;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class RemoteConfigProcessorImplTest {
  @Mock ProfilingSupervisor profilingSupervisor;
  @Mock SnapshotProfilingSupervisor snapshotProfilingSupervisor;
  @Mock JmxMetricInsightSupervisor jmxMetricInsightSupervisor;
  @Mock EffectiveConfigReporter effectiveConfigReporter;
  @Mock OpampClient opampClient;
  private RemoteConfigProcessorImpl handler;

  @BeforeEach
  void setUp() {
    ProfilerConfiguration.SUPPLIER.configure(ProfilerConfiguration.defaultConfiguration());
    SnapshotProfilingConfiguration.SUPPLIER.configure(
        SnapshotProfilingConfiguration.defaultConfiguration());
    handler =
        new RemoteConfigProcessorImpl(
            profilingSupervisor,
            snapshotProfilingSupervisor,
            jmxMetricInsightSupervisor,
            effectiveConfigReporter);
  }

  @AfterEach
  void tearDown() {
    ProfilerConfiguration.SUPPLIER.reset();
    SnapshotProfilingConfiguration.SUPPLIER.reset();
  }

  @Test
  void shouldMarkRemoteConfigAsApplyingWhenProcessingStarts() {
    // given
    ByteString configHash = ByteString.encodeUtf8("test-config-hash");
    AgentRemoteConfig remoteConfig = createRemoteConfig(configHash, "test-config:");

    // when
    handler.applyConfig(remoteConfig, opampClient);

    // then
    RemoteConfigStatus status = getInitialReportedRemoteConfigStatus();
    assertThat(status.last_remote_config_hash).isEqualTo(configHash);
    assertThat(status.status).isEqualTo(RemoteConfigStatuses.RemoteConfigStatuses_APPLYING);
    assertThat(status.error_message).isEmpty();
  }

  @Test
  void shouldMarkRemoteConfigAsAppliedWhenProfilingConfigIsNotProvided() {
    // given
    String remoteConfigYaml = "test-config:";
    ByteString configHash = ByteString.encodeUtf8("test-config-hash");
    AgentRemoteConfig remoteConfig =
        createRemoteConfig(
            configHash,
            Map.of(
                "splunk.remote.config",
                new AgentConfigFile.Builder()
                    .body(ByteString.encodeUtf8(remoteConfigYaml))
                    .build()));

    // when
    handler.applyConfig(remoteConfig, opampClient);

    // then
    RemoteConfigStatus status = getFinalReportedRemoteConfigStatus();
    assertThat(status.last_remote_config_hash).isEqualTo(configHash);
    assertThat(status.status).isEqualTo(RemoteConfigStatuses.RemoteConfigStatuses_APPLIED);
    assertThat(status.error_message).isEmpty();
    assertThat(ProfilerConfiguration.SUPPLIER.get().isEnabled()).isFalse();
    verify(effectiveConfigReporter).reportEffectiveConfigIfChanged();
    verifyNoInteractions(
        profilingSupervisor, snapshotProfilingSupervisor, jmxMetricInsightSupervisor);
  }

  @Test
  void shouldReportErrorWhenRemoteConfigProcessingFailed() {
    // given
    String remoteConfigYaml =
        """
            distribution:
              splunk:
                profiling:
            INVALID YAML HERE
        """;
    ByteString configHash = ByteString.encodeUtf8("test-config-hash");
    AgentRemoteConfig remoteConfig = createRemoteConfig(configHash, remoteConfigYaml);

    // when
    handler.applyConfig(remoteConfig, opampClient);

    // then
    RemoteConfigStatus status = getFinalReportedRemoteConfigStatus();
    assertThat(status.last_remote_config_hash).isEqualTo(configHash);
    assertThat(status.status).isEqualTo(RemoteConfigStatuses.RemoteConfigStatuses_FAILED);
    assertThat(status.error_message).startsWith("Exception occurred:");
    assertThat(ProfilerConfiguration.SUPPLIER.get().isEnabled()).isFalse();
    assertThat(ProfilerConfiguration.SUPPLIER.get().getCallStackInterval().toMillis())
        .isEqualTo(10000);
    verifyNoInteractions(
        profilingSupervisor, snapshotProfilingSupervisor, jmxMetricInsightSupervisor);
    verify(effectiveConfigReporter).reportEffectiveConfigIfChanged();
  }

  @Test
  void shouldIgnoreRemoteConfigWithoutExpectedConfigFile() {
    // given
    AgentRemoteConfig remoteConfig =
        createRemoteConfig(
            ByteString.encodeUtf8("test-config-hash"),
            Map.of(
                "other.config",
                new AgentConfigFile.Builder().body(ByteString.encodeUtf8("test-config")).build()));

    // when
    handler.applyConfig(remoteConfig, opampClient);

    // then
    assertThat(ProfilerConfiguration.SUPPLIER.get().isEnabled()).isFalse();
    verifyNoInteractions(
        opampClient, profilingSupervisor, snapshotProfilingSupervisor, jmxMetricInsightSupervisor);
    verify(effectiveConfigReporter, never()).reportEffectiveConfigIfChanged();
  }

  @Nested
  class JmxConfigurationTest {
    @RegisterExtension static final AutoCleanupExtension cleanup = AutoCleanupExtension.create();

    @Test
    void appliesAllSupportedJmxSettingsFromRemoteYaml(@TempDir Path tempDir) throws Exception {
      // given
      Path rulesFile = tempDir.resolve("remote-jmx-rules.yaml");
      Files.writeString(
          rulesFile,
          """
          rules:
            - bean: splunk.test:type=RemoteJmxMonitor
              mapping:
                CallCount:
                  metric: test.jmx.allowed.file
                  type: counter
                  unit: "{call}"
          """);
      registerMBean(
          "Catalina:type=GlobalRequestProcessor,name=remote-jmx-test",
          new StandardMBean(() -> 7, TomcatRequestProcessorMBean.class));
      var reader = InMemoryMetricReader.create();
      AgentRemoteConfig remoteConfig =
          createRemoteConfig(
              ByteString.encodeUtf8("jmx-config-hash"),
              """
              instrumentation/development:
                java:
                  jmx:
                    discovery:
                      delay: 1000
                    config:
                      - '%s'
                    metrics:
                      included: [test.jmx.allowed.*, tomcat.request.count]
                      excluded: [test.jmx.allowed.excluded]
                      experimental:
                        included: [tomcat.request.count]
                    rules:
                      - bean: java.lang:type=ClassLoading
                        mapping:
                          LoadedClassCount:
                            metric: test.jmx.allowed.inline
                            type: gauge
                            unit: "{class}"
                          TotalLoadedClassCount:
                            metric: test.jmx.allowed.excluded
                            type: counter
                            unit: "{class}"
                          UnloadedClassCount:
                            metric: test.jmx.unselected
                            type: counter
                            unit: "{class}"
              """
                  .formatted(rulesFile.toString().replace("'", "''")));

      AgentDistributionConfig.resetForTest();
      try (var sdk =
              OpenTelemetrySdk.builder()
                  .setMeterProvider(SdkMeterProvider.builder().registerMetricReader(reader).build())
                  .build();
          var supervisor =
              JmxMetricInsightSupervisor.initialize(sdk, DeclarativeConfigProperties.empty())) {
        supervisor.start();
        var processor =
            new RemoteConfigProcessorImpl(
                profilingSupervisor,
                snapshotProfilingSupervisor,
                supervisor,
                effectiveConfigReporter);

        // when
        processor.applyConfig(remoteConfig, opampClient);

        // then
        assertThat(getFinalReportedRemoteConfigStatus().status)
            .isEqualTo(RemoteConfigStatuses.RemoteConfigStatuses_APPLIED);
        verifyNoInteractions(profilingSupervisor, snapshotProfilingSupervisor);
        verify(effectiveConfigReporter).reportEffectiveConfigIfChanged();
        awaitJmxMetrics(reader, "test.jmx.allowed.inline", "tomcat.request.count");

        // when
        // Register after the first discovery so the file metric requires another discovery cycle.
        registerMBean(
            "splunk.test:type=RemoteJmxMonitor",
            new StandardMBean(() -> 7, CallMonitorMBean.class));

        // then
        awaitJmxMetrics(
            reader, "test.jmx.allowed.inline", "test.jmx.allowed.file", "tomcat.request.count");
      }
    }

    @ParameterizedTest
    @ValueSource(strings = {"jmx:", "jmx: {}"})
    void forwardsAnEmptyInstrumentationJmxNode(String jmxNode) throws Exception {
      // given
      AgentRemoteConfig remoteConfig =
          createRemoteConfig(
              ByteString.encodeUtf8("jmx-config-hash"),
              """
              instrumentation/development:
                java:
                  %s
              """
                  .formatted(jmxNode));

      // when
      handler.applyConfig(remoteConfig, opampClient);

      // then
      ArgumentCaptor<DeclarativeConfigProperties> configuration =
          ArgumentCaptor.forClass(DeclarativeConfigProperties.class);
      verify(jmxMetricInsightSupervisor).applyConfiguration(configuration.capture());
      assertThat(configuration.getValue().getPropertyKeys()).isEmpty();
      assertThat(getFinalReportedRemoteConfigStatus().status)
          .isEqualTo(RemoteConfigStatuses.RemoteConfigStatuses_APPLIED);
    }

    @Test
    void reportsFailedRemoteConfigStatusWhenJmxUpdateIsRejected() throws Exception {
      // given
      doThrow(new IllegalArgumentException("Invalid JMX rules"))
          .when(jmxMetricInsightSupervisor)
          .applyConfiguration(any());
      AgentRemoteConfig remoteConfig =
          createRemoteConfig(
              ByteString.encodeUtf8("jmx-config-hash"),
              """
              instrumentation/development:
                java:
                  jmx: {}
              """);

      // when
      handler.applyConfig(remoteConfig, opampClient);

      // then
      RemoteConfigStatus status = getFinalReportedRemoteConfigStatus();
      assertThat(status.status).isEqualTo(RemoteConfigStatuses.RemoteConfigStatuses_FAILED);
      assertThat(status.error_message).contains("Invalid JMX rules");
      verify(effectiveConfigReporter).reportEffectiveConfigIfChanged();
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
          "{}",
          "instrumentation/development: {}",
          """
          instrumentation/development:
            java:
              jdbc: {}
          """
        })
    void ignoresConfigurationWithoutInstrumentationJmxNode(String yaml) {
      // given
      AgentRemoteConfig remoteConfig =
          createRemoteConfig(ByteString.encodeUtf8("jmx-config-hash"), yaml);

      // when
      handler.applyConfig(remoteConfig, opampClient);

      // then
      verifyNoInteractions(
          jmxMetricInsightSupervisor, profilingSupervisor, snapshotProfilingSupervisor);
      assertThat(getFinalReportedRemoteConfigStatus().status)
          .isEqualTo(RemoteConfigStatuses.RemoteConfigStatuses_APPLIED);
      verify(effectiveConfigReporter).reportEffectiveConfigIfChanged();
    }

    private static void registerMBean(String objectName, StandardMBean mBean) throws Exception {
      var server = ManagementFactory.getPlatformMBeanServer();
      var name = new ObjectName(objectName);
      server.registerMBean(mBean, name);
      cleanup.deferCleanup(() -> server.unregisterMBean(name));
    }

    private static void awaitJmxMetrics(InMemoryMetricReader reader, String... names) {
      await()
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(() ->
              assertThat(reader.collectAllMetrics())
                  .filteredOn(metric ->
                      metric.getInstrumentationScopeInfo().getName().equals("io.opentelemetry.jmx"))
                  .extracting(MetricData::getName)
                  .containsExactlyInAnyOrder(names));
    }

    public interface CallMonitorMBean {
      long getCallCount();
    }

    public interface TomcatRequestProcessorMBean {
      long getrequestCount();
    }
  }

  @Nested
  class AlwaysOnProfilerTest {
    @Test
    void shouldStartProfilingWhenRemoteConfigEnablesProfiler() {
      // given
      String remoteConfigYaml =
          """
              distribution:
                splunk:
                  profiling:
                    always_on:
                      cpu_profiler:
          """;
      ByteString configHash = ByteString.encodeUtf8("test-config-hash");
      AgentRemoteConfig remoteConfig = createRemoteConfig(configHash, remoteConfigYaml);

      // when
      handler.applyConfig(remoteConfig, opampClient);

      // then
      RemoteConfigStatus status = getFinalReportedRemoteConfigStatus();
      assertThat(status.last_remote_config_hash).isEqualTo(configHash);
      assertThat(status.status).isEqualTo(RemoteConfigStatuses.RemoteConfigStatuses_APPLIED);
      assertThat(status.error_message).isEmpty();
      assertThat(ProfilerConfiguration.SUPPLIER.get().isEnabled()).isTrue();
      verify(profilingSupervisor).requestReinitializeProfiling();
      verifyNoMoreInteractions(profilingSupervisor);
      verifyNoInteractions(snapshotProfilingSupervisor);
      verify(effectiveConfigReporter).reportEffectiveConfigIfChanged();
    }

    @Test
    void shouldUpdateProfilerConfigWhileRunning() {
      // given
      ProfilerConfiguration.SUPPLIER.configure(
          ProfilerConfiguration.builder().setEnabled(true).build());

      String remoteConfigYaml =
          """
              distribution:
                splunk:
                  profiling:
                    always_on:
                      cpu_profiler:
                        sampling_interval: 123
                        report_locks: true
                      memory_profiler:
          """;
      ByteString configHash = ByteString.encodeUtf8("test-config-hash");
      AgentRemoteConfig remoteConfig = createRemoteConfig(configHash, remoteConfigYaml);

      // when
      handler.applyConfig(remoteConfig, opampClient);

      // then
      ProfilerConfiguration configuration = ProfilerConfiguration.SUPPLIER.get();
      assertThat(configuration.isEnabled()).isTrue();
      assertThat(configuration.getCallStackInterval().toMillis()).isEqualTo(123);
      assertThat(configuration.getLocksEnabled()).isTrue();
      assertThat(configuration.getMemoryEnabled()).isTrue();
      verify(profilingSupervisor).requestReinitializeProfiling();
      verifyNoMoreInteractions(profilingSupervisor);
      verifyNoInteractions(snapshotProfilingSupervisor);
      verify(effectiveConfigReporter).reportEffectiveConfigIfChanged();
    }

    @Test
    void shouldStopProfilingWhenRemoteConfigDisablesProfiler() {
      // given
      ProfilerConfiguration.SUPPLIER.configure(
          ProfilerConfiguration.builder().setEnabled(true).build());
      String remoteConfigYaml =
          """
              distribution:
                splunk:
                  profiling:
                    always_on:
          """;
      ByteString configHash = ByteString.encodeUtf8("test-config-hash");
      AgentRemoteConfig remoteConfig = createRemoteConfig(configHash, remoteConfigYaml);

      // when
      handler.applyConfig(remoteConfig, opampClient);

      // then
      RemoteConfigStatus status = getFinalReportedRemoteConfigStatus();
      assertThat(status.last_remote_config_hash).isEqualTo(configHash);
      assertThat(status.status).isEqualTo(RemoteConfigStatuses.RemoteConfigStatuses_APPLIED);
      assertThat(status.error_message).isEmpty();
      assertThat(ProfilerConfiguration.SUPPLIER.get().isEnabled()).isFalse();
      verify(profilingSupervisor).requestReinitializeProfiling();
      verify(profilingSupervisor, never()).requestStartProfiling();
      verifyNoInteractions(snapshotProfilingSupervisor);
      verify(effectiveConfigReporter).reportEffectiveConfigIfChanged();
    }

    @Test
    void shouldNotReconfigureProfilingWhenThereIsNoAlwaysOnProfilerConfig() {
      // given
      ProfilerConfiguration initialConfiguration =
          ProfilerConfiguration.builder().setEnabled(true).build();
      ProfilerConfiguration.SUPPLIER.configure(initialConfiguration);
      String remoteConfigYaml =
          """
              distribution:
                splunk:
                  profiling:
          """;
      ByteString configHash = ByteString.encodeUtf8("test-config-hash");
      AgentRemoteConfig remoteConfig = createRemoteConfig(configHash, remoteConfigYaml);

      // when
      handler.applyConfig(remoteConfig, opampClient);

      // then
      assertThat(ProfilerConfiguration.SUPPLIER.get()).isSameAs(initialConfiguration);
      verifyNoInteractions(profilingSupervisor);
    }
  }

  @Nested
  class SnapshotProfilingSupervisorTest {
    @Test
    void shouldStartProfilingWhenRemoteConfigEnablesProfiler() {
      // given
      String remoteConfigYaml =
          """
              distribution:
                splunk:
                  profiling:
                    callgraphs:
          """;
      ByteString configHash = ByteString.encodeUtf8("test-config-hash");
      AgentRemoteConfig remoteConfig = createRemoteConfig(configHash, remoteConfigYaml);

      // when
      handler.applyConfig(remoteConfig, opampClient);

      // then
      RemoteConfigStatus status = getFinalReportedRemoteConfigStatus();
      assertThat(status.last_remote_config_hash).isEqualTo(configHash);
      assertThat(status.status).isEqualTo(RemoteConfigStatuses.RemoteConfigStatuses_APPLIED);
      assertThat(status.error_message).isEmpty();
      assertThat(SnapshotProfilingConfiguration.SUPPLIER.get().isEnabled()).isTrue();
      verify(snapshotProfilingSupervisor).requestReinitializeProfiling();
      verifyNoMoreInteractions(snapshotProfilingSupervisor);
      verifyNoInteractions(profilingSupervisor);
      verify(effectiveConfigReporter).reportEffectiveConfigIfChanged();
    }

    @Test
    void shouldNotReinitializeProfilingWhenConfigurationDoesNotChange() {
      // given
      SnapshotProfilingConfiguration.SUPPLIER.configure(
          SnapshotProfilingConfiguration.builder().setEnabled(true).build());
      String remoteConfigYaml =
          """
              distribution:
                splunk:
                  profiling:
                    callgraphs:
          """;
      ByteString configHash = ByteString.encodeUtf8("test-config-hash");
      AgentRemoteConfig remoteConfig = createRemoteConfig(configHash, remoteConfigYaml);

      // when
      handler.applyConfig(remoteConfig, opampClient);

      // then
      assertThat(SnapshotProfilingConfiguration.SUPPLIER.get().isEnabled()).isTrue();
      verifyNoInteractions(profilingSupervisor, snapshotProfilingSupervisor);
      verify(effectiveConfigReporter).reportEffectiveConfigIfChanged();
    }

    @Test
    void shouldUpdateCallgraphsSettingsFromRemoteConfig() {
      SnapshotProfilingConfiguration.SUPPLIER.configure(
          SnapshotProfilingConfiguration.builder().setEnabled(true).build());
      String remoteConfigYaml =
          """
          distribution:
            splunk:
              profiling:
                callgraphs:
                  selection_probability: 0.5
                  sampling_interval: 123
                  report_locks: true
          """;
      AgentRemoteConfig remoteConfig =
          createRemoteConfig(ByteString.encodeUtf8("test-config-hash"), remoteConfigYaml);

      handler.applyConfig(remoteConfig, opampClient);

      SnapshotProfilingConfiguration configuration = SnapshotProfilingConfiguration.SUPPLIER.get();
      assertThat(configuration.getSnapshotSelectionProbability()).isEqualTo(0.5);
      assertThat(configuration.getSamplingInterval()).isEqualTo(Duration.ofMillis(123));
      assertThat(configuration.getLocksEnabled()).isTrue();
      verify(snapshotProfilingSupervisor).requestReinitializeProfiling();
      verifyNoMoreInteractions(snapshotProfilingSupervisor);
      verifyNoInteractions(profilingSupervisor);
    }

    @Test
    void shouldStopProfilingWhenRemoteConfigDisablesProfiler() {
      // given
      SnapshotProfilingConfiguration.SUPPLIER.configure(
          SnapshotProfilingConfiguration.builder().setEnabled(true).build());
      String remoteConfigYaml =
          """
              distribution:
                splunk:
                  profiling:
          """;
      ByteString configHash = ByteString.encodeUtf8("test-config-hash");
      AgentRemoteConfig remoteConfig = createRemoteConfig(configHash, remoteConfigYaml);

      // when
      handler.applyConfig(remoteConfig, opampClient);

      // then
      RemoteConfigStatus status = getFinalReportedRemoteConfigStatus();
      assertThat(status.last_remote_config_hash).isEqualTo(configHash);
      assertThat(status.status).isEqualTo(RemoteConfigStatuses.RemoteConfigStatuses_APPLIED);
      assertThat(status.error_message).isEmpty();
      assertThat(SnapshotProfilingConfiguration.SUPPLIER.get().isEnabled()).isFalse();
      verify(snapshotProfilingSupervisor).requestReinitializeProfiling();
      verifyNoMoreInteractions(snapshotProfilingSupervisor);
      verifyNoInteractions(profilingSupervisor);
      verify(effectiveConfigReporter).reportEffectiveConfigIfChanged();
    }
  }

  private RemoteConfigStatus getInitialReportedRemoteConfigStatus() {
    return getReportedRemoteConfigStatuses().get(0);
  }

  private RemoteConfigStatus getFinalReportedRemoteConfigStatus() {
    return getReportedRemoteConfigStatuses().get(1);
  }

  private List<RemoteConfigStatus> getReportedRemoteConfigStatuses() {
    ArgumentCaptor<RemoteConfigStatus> statusCaptor =
        ArgumentCaptor.forClass(RemoteConfigStatus.class);
    verify(opampClient, times(2)).setRemoteConfigStatus(statusCaptor.capture());
    return statusCaptor.getAllValues();
  }

  private static AgentRemoteConfig createRemoteConfig(ByteString configHash, String config) {
    return createRemoteConfig(
        configHash,
        Map.of(
            "splunk.remote.config",
            new AgentConfigFile.Builder().body(ByteString.encodeUtf8(config)).build()));
  }

  private static AgentRemoteConfig createRemoteConfig(
      ByteString configHash, Map<String, AgentConfigFile> configMap) {
    return new AgentRemoteConfig.Builder()
        .config_hash(configHash)
        .config(new AgentConfigMap.Builder().config_map(configMap).build())
        .build();
  }
}
