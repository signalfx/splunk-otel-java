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

import static com.splunk.opentelemetry.opamp.OpampClientConfiguration.DEFAULT_REMOTE_CONFIGURATION_THROTTLE_INTERVAL_MILLIS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.splunk.opentelemetry.opamp.effectiveconfig.EffectiveConfigReporter;
import com.splunk.opentelemetry.profiler.ProfilerConfiguration;
import com.splunk.opentelemetry.profiler.ProfilingSupervisor;
import com.splunk.opentelemetry.profiler.snapshot.SnapshotProfilingConfiguration;
import com.splunk.opentelemetry.profiler.snapshot.SnapshotProfilingDeclarativeConfigurationFactory;
import com.splunk.opentelemetry.profiler.snapshot.SnapshotProfilingSupervisor;
import io.opentelemetry.opamp.client.OpampClient;
import io.opentelemetry.sdk.testing.time.TestClock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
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
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class RemoteConfigProcessorImplTest {
  private static final String INVALID_REMOTE_CONFIG_YAML =
      """
      distribution:
        splunk:
          profiling: [
      """;

  @Mock ProfilingSupervisor profilingSupervisor;
  @Mock SnapshotProfilingSupervisor snapshotProfilingSupervisor;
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
            effectiveConfigReporter,
            DEFAULT_REMOTE_CONFIGURATION_THROTTLE_INTERVAL_MILLIS);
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
    verifyNoInteractions(profilingSupervisor, snapshotProfilingSupervisor);
  }

  @Test
  void shouldReportErrorWhenRemoteConfigProcessingFailed() {
    // given
    ByteString configHash = ByteString.encodeUtf8("test-config-hash");
    AgentRemoteConfig remoteConfig = createRemoteConfig(configHash, INVALID_REMOTE_CONFIG_YAML);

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
    verifyNoInteractions(profilingSupervisor, snapshotProfilingSupervisor);
    verify(effectiveConfigReporter).reportEffectiveConfigIfChanged();
  }

  @Test
  void shouldRetainAppliedConfigWhenSnapshotPreparationFails() {
    String configYaml =
        """
        distribution:
          splunk:
            profiling:
              always_on:
                cpu_profiler:
                  sampling_interval: %d
              callgraphs:
                sampling_interval: %d
        """;
    ByteString initialHash = ByteString.encodeUtf8("initial");
    AgentRemoteConfig initialConfig =
        createRemoteConfig(initialHash, configYaml.formatted(100, 20));
    ByteString updatedHash = ByteString.encodeUtf8("updated");
    AgentRemoteConfig updatedConfig =
        createRemoteConfig(updatedHash, configYaml.formatted(200, 30));
    RemoteConfigProcessorImpl processor =
        new RemoteConfigProcessorImpl(
            profilingSupervisor, snapshotProfilingSupervisor, effectiveConfigReporter, 0);

    processor.applyConfig(initialConfig, opampClient);
    ProfilerConfiguration initialProfilerConfig = ProfilerConfiguration.SUPPLIER.get();
    SnapshotProfilingConfiguration initialSnapshotConfig =
        SnapshotProfilingConfiguration.SUPPLIER.get();
    clearInvocations(opampClient, profilingSupervisor, snapshotProfilingSupervisor);

    try (MockedStatic<SnapshotProfilingDeclarativeConfigurationFactory> snapshotFactory =
        mockStatic(SnapshotProfilingDeclarativeConfigurationFactory.class)) {
      snapshotFactory
          .when(() -> SnapshotProfilingDeclarativeConfigurationFactory.create(any()))
          .thenThrow(new IllegalArgumentException("Invalid snapshot configuration"));
      processor.applyConfig(updatedConfig, opampClient);
    }

    RemoteConfigStatus status = getFinalReportedRemoteConfigStatus();
    assertThat(status.last_remote_config_hash).isEqualTo(updatedHash);
    assertThat(status.status).isEqualTo(RemoteConfigStatuses.RemoteConfigStatuses_FAILED);
    assertThat(status.error_message).contains("Invalid snapshot configuration");
    assertThat(ProfilerConfiguration.SUPPLIER.get()).isSameAs(initialProfilerConfig);
    assertThat(SnapshotProfilingConfiguration.SUPPLIER.get()).isSameAs(initialSnapshotConfig);
    verifyNoInteractions(profilingSupervisor, snapshotProfilingSupervisor);

    clearInvocations(opampClient);
    processor.applyConfig(initialConfig, opampClient);
    verify(opampClient)
        .setRemoteConfigStatus(
            new RemoteConfigStatus.Builder()
                .last_remote_config_hash(initialHash)
                .status(RemoteConfigStatuses.RemoteConfigStatuses_APPLIED)
                .build());
    verifyNoMoreInteractions(opampClient);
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
    verifyNoInteractions(opampClient, profilingSupervisor, snapshotProfilingSupervisor);
    verify(effectiveConfigReporter, never()).reportEffectiveConfigIfChanged();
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

  @Test
  void shouldApplyThrottledConfigWhenResentAfterInterval() {
    // given
    AgentRemoteConfig initialConfig =
        createRemoteConfig(ByteString.encodeUtf8("initial"), "initial-config:");
    ByteString updatedConfigHash = ByteString.encodeUtf8("updated");
    AgentRemoteConfig updatedConfig =
        createRemoteConfig(
            updatedConfigHash,
            """
            distribution:
              splunk:
                profiling:
                  always_on:
                    cpu_profiler:
            """);
    long intervalMillis = 60000;
    TestClock clock = TestClock.create();
    RemoteConfigProcessorImpl processor =
        new RemoteConfigProcessorImpl(
            profilingSupervisor,
            snapshotProfilingSupervisor,
            effectiveConfigReporter,
            new Throttler(intervalMillis, clock));
    processor.applyConfig(initialConfig, opampClient);
    clearInvocations(opampClient, effectiveConfigReporter);

    // when an update arrives during the throttle interval
    clock.advance(intervalMillis / 2, TimeUnit.MILLISECONDS);
    processor.applyConfig(updatedConfig, opampClient);

    // then
    assertThat(ProfilerConfiguration.SUPPLIER.get().isEnabled()).isFalse();
    verifyNoInteractions(opampClient, effectiveConfigReporter, profilingSupervisor);

    // when the same update is resent after the interval
    clock.advance(intervalMillis, TimeUnit.MILLISECONDS);
    processor.applyConfig(updatedConfig, opampClient);

    // then
    assertThat(ProfilerConfiguration.SUPPLIER.get().isEnabled()).isTrue();
    verify(profilingSupervisor).requestReinitializeProfiling();
    RemoteConfigStatus status = getFinalReportedRemoteConfigStatus();
    assertThat(status.last_remote_config_hash).isEqualTo(updatedConfigHash);
    assertThat(status.status).isEqualTo(RemoteConfigStatuses.RemoteConfigStatuses_APPLIED);
  }

  @Test
  void shouldThrottleDifferentHashWithUnchangedSplunkConfig() {
    // given
    ByteString firstHash = ByteString.encodeUtf8("first");
    ByteString secondHash = ByteString.encodeUtf8("second");
    AgentConfigFile remoteConfigFile =
        new AgentConfigFile.Builder().body(ByteString.encodeUtf8("test-config:")).build();
    AgentConfigFile otherConfigFile =
        new AgentConfigFile.Builder().body(ByteString.encodeUtf8("metadata:")).build();

    AgentRemoteConfig firstConfig =
        createRemoteConfig(firstHash, Map.of("splunk.remote.config", remoteConfigFile));
    AgentRemoteConfig secondConfigWithExtraFile =
        createRemoteConfig(
            secondHash,
            Map.of("splunk.remote.config", remoteConfigFile, "other.config", otherConfigFile));

    RemoteConfigProcessorImpl processor =
        new RemoteConfigProcessorImpl(
            profilingSupervisor,
            snapshotProfilingSupervisor,
            effectiveConfigReporter,
            new Throttler(60000, TestClock.create()));
    processor.applyConfig(firstConfig, opampClient);
    clearInvocations(opampClient, effectiveConfigReporter);

    // when
    processor.applyConfig(secondConfigWithExtraFile, opampClient);

    // then
    verifyNoInteractions(opampClient, effectiveConfigReporter);
  }

  @Test
  void shouldApplyNewConfigImmediatelyAfterResendOfAppliedConfig() {
    // given
    ByteString initialConfigHash = ByteString.encodeUtf8("initial");
    AgentRemoteConfig initialConfig = createRemoteConfig(initialConfigHash, "initial-config:");
    ByteString updatedConfigHash = ByteString.encodeUtf8("updated");
    AgentRemoteConfig updatedConfig = createRemoteConfig(updatedConfigHash, "updated-config:");

    long intervalMillis = 60000;
    TestClock clock = TestClock.create();
    RemoteConfigProcessorImpl processor =
        new RemoteConfigProcessorImpl(
            profilingSupervisor,
            snapshotProfilingSupervisor,
            effectiveConfigReporter,
            new Throttler(intervalMillis, clock));

    processor.applyConfig(initialConfig, opampClient);
    clearInvocations(opampClient);
    clock.advance(intervalMillis + 1, TimeUnit.MILLISECONDS);

    // when the applied config is resent after the interval
    processor.applyConfig(initialConfig, opampClient);

    // then
    verify(opampClient)
        .setRemoteConfigStatus(
            new RemoteConfigStatus.Builder()
                .last_remote_config_hash(initialConfigHash)
                .status(RemoteConfigStatuses.RemoteConfigStatuses_APPLIED)
                .build());
    verifyNoMoreInteractions(opampClient);
    clearInvocations(opampClient);

    // when a new config arrives immediately after the resend
    processor.applyConfig(updatedConfig, opampClient);

    // then
    RemoteConfigStatus status = getFinalReportedRemoteConfigStatus();
    assertThat(status.last_remote_config_hash).isEqualTo(updatedConfigHash);
    assertThat(status.status).isEqualTo(RemoteConfigStatuses.RemoteConfigStatuses_APPLIED);
  }

  @Test
  void shouldThrottleUpdateAfterFirstRemoteConfigFailsToParse() {
    // given
    String validConfigYaml =
        """
        distribution:
          splunk:
            profiling:
              callgraphs: {}
        """;
    AgentRemoteConfig invalidConfig =
        createRemoteConfig(ByteString.encodeUtf8("invalid"), INVALID_REMOTE_CONFIG_YAML);
    AgentRemoteConfig validConfig =
        createRemoteConfig(ByteString.encodeUtf8("valid"), validConfigYaml);

    TestClock clock = TestClock.create(Instant.EPOCH);
    RemoteConfigProcessorImpl processor =
        new RemoteConfigProcessorImpl(
            profilingSupervisor,
            snapshotProfilingSupervisor,
            effectiveConfigReporter,
            new Throttler(60000, clock));

    processor.applyConfig(invalidConfig, opampClient);
    clearInvocations(opampClient, effectiveConfigReporter);

    // when
    clock.advance(1, TimeUnit.SECONDS);
    processor.applyConfig(validConfig, opampClient);

    // then
    verifyNoInteractions(
        opampClient, effectiveConfigReporter, profilingSupervisor, snapshotProfilingSupervisor);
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
