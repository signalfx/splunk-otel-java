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
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.splunk.opentelemetry.opamp.effectiveconfig.EffectiveConfigReporter;
import com.splunk.opentelemetry.profiler.ProfilerConfiguration;
import com.splunk.opentelemetry.profiler.ProfilingSupervisor;
import com.splunk.opentelemetry.profiler.snapshot.SnapshotProfilingConfiguration;
import com.splunk.opentelemetry.profiler.snapshot.SnapshotProfilingSupervisor;
import io.opentelemetry.opamp.client.OpampClient;
import io.opentelemetry.sdk.common.Clock;
import java.time.Duration;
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
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class RemoteConfigProcessorImplTest {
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
            profilingSupervisor, snapshotProfilingSupervisor, effectiveConfigReporter);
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
    verifyNoInteractions(profilingSupervisor, snapshotProfilingSupervisor);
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
  void shouldAcknowledgeUnchangedConfigContentWithDifferentHash() {
    // given
    String remoteConfigYaml =
        """
        distribution:
          splunk:
            profiling:
              callgraphs:
                sampling_interval: 10
        """;
    String otherConfigYaml =
        """
        metadata:
          environment: test
        """;
    ByteString firstHash = ByteString.encodeUtf8("first");
    ByteString secondHash = ByteString.encodeUtf8("second");
    AgentConfigFile remoteConfigFile =
        new AgentConfigFile.Builder().body(ByteString.encodeUtf8(remoteConfigYaml)).build();
    AgentConfigFile otherConfigFile =
        new AgentConfigFile.Builder().body(ByteString.encodeUtf8(otherConfigYaml)).build();

    AgentRemoteConfig firstConfig = createRemoteConfig(firstHash, remoteConfigYaml);
    AgentRemoteConfig secondConfigWithExtraFile =
        createRemoteConfig(
            secondHash,
            Map.of("splunk.remote.config", remoteConfigFile, "other.config", otherConfigFile));

    // when
    handler.applyConfig(firstConfig, opampClient);
    handler.applyConfig(secondConfigWithExtraFile, opampClient);

    // then
    ArgumentCaptor<RemoteConfigStatus> statusCaptor =
        ArgumentCaptor.forClass(RemoteConfigStatus.class);
    verify(opampClient, times(3)).setRemoteConfigStatus(statusCaptor.capture());
    RemoteConfigStatus status = statusCaptor.getValue();
    assertThat(status.last_remote_config_hash).isEqualTo(secondHash);
    assertThat(status.status).isEqualTo(RemoteConfigStatuses.RemoteConfigStatuses_APPLIED);
    assertThat(status.error_message).isEmpty();
    verify(effectiveConfigReporter).reportEffectiveConfigIfChanged();
  }

  @Test
  void shouldApplyThrottledUpdateAtTheEndOfTheOriginalInterval() {
    // given
    String initialConfigYaml =
        """
        distribution:
          splunk:
            profiling:
              callgraphs:
                sampling_interval: 10
        """;
    String updatedConfigYaml =
        """
        distribution:
          splunk:
            profiling:
              callgraphs:
                sampling_interval: 20
        """;
    ByteString updatedConfigHash = ByteString.encodeUtf8("updated");
    AgentRemoteConfig initialConfig =
        createRemoteConfig(ByteString.encodeUtf8("initial"), initialConfigYaml);
    AgentRemoteConfig updatedConfig = createRemoteConfig(updatedConfigHash, updatedConfigYaml);

    long intervalMillis = 60000;
    long firstReceiptNanos = TimeUnit.SECONDS.toNanos(1);
    long endOfThrottlingPeriodNanos =
        firstReceiptNanos + TimeUnit.MILLISECONDS.toNanos(intervalMillis);
    Clock clock = mock(Clock.class);
    when(clock.nanoTime())
        .thenReturn(firstReceiptNanos, endOfThrottlingPeriodNanos - 1, endOfThrottlingPeriodNanos);
    RemoteConfigProcessorImpl processor =
        new RemoteConfigProcessorImpl(
            profilingSupervisor,
            snapshotProfilingSupervisor,
            effectiveConfigReporter,
            intervalMillis,
            clock);

    // when
    processor.applyConfig(initialConfig, opampClient);
    processor.applyConfig(updatedConfig, opampClient);
    processor.applyConfig(updatedConfig, opampClient);

    // then
    ArgumentCaptor<RemoteConfigStatus> statusCaptor =
        ArgumentCaptor.forClass(RemoteConfigStatus.class);
    verify(opampClient, times(5)).setRemoteConfigStatus(statusCaptor.capture());
    List<RemoteConfigStatus> statuses = statusCaptor.getAllValues();

    RemoteConfigStatus throttledStatus = statuses.get(2);
    assertThat(throttledStatus.last_remote_config_hash).isEqualTo(updatedConfigHash);
    assertThat(throttledStatus.status).isEqualTo(RemoteConfigStatuses.RemoteConfigStatuses_FAILED);
    assertThat(throttledStatus.error_message).isEqualTo("THROTTLED");

    RemoteConfigStatus retriedStatus = statuses.get(4);
    assertThat(retriedStatus.last_remote_config_hash).isEqualTo(updatedConfigHash);
    assertThat(retriedStatus.status).isEqualTo(RemoteConfigStatuses.RemoteConfigStatuses_APPLIED);
  }

  @Test
  void shouldKeepOriginalThrottleWindowWhenRemoteConfigIsResent() {
    // given
    String initialConfigYaml =
        """
        distribution:
          splunk:
            profiling:
              callgraphs: {}
        """;
    String updatedConfigYaml =
        """
        distribution:
          splunk:
            profiling: {}
        """;
    AgentRemoteConfig initialConfig =
        createRemoteConfig(ByteString.encodeUtf8("initial"), initialConfigYaml);
    ByteString updatedConfigHash = ByteString.encodeUtf8("updated");
    AgentRemoteConfig updatedConfig = createRemoteConfig(updatedConfigHash, updatedConfigYaml);

    long intervalMillis = 60000;
    long intervalNanos = TimeUnit.MILLISECONDS.toNanos(intervalMillis);
    long firstReceiptNanos = TimeUnit.SECONDS.toNanos(1);
    long resendNanos = firstReceiptNanos + intervalNanos / 2;
    long endOfThrottlingPeriodNanos = firstReceiptNanos + intervalNanos;
    long justBeforeEndOfThrottlingPeriodNanos = endOfThrottlingPeriodNanos - TimeUnit.MILLISECONDS.toNanos(1);
    Clock clock = mock(Clock.class);
    when(clock.nanoTime())
        .thenReturn(firstReceiptNanos, resendNanos, justBeforeEndOfThrottlingPeriodNanos, endOfThrottlingPeriodNanos);
    RemoteConfigProcessorImpl processor =
        new RemoteConfigProcessorImpl(
            profilingSupervisor,
            snapshotProfilingSupervisor,
            effectiveConfigReporter,
            intervalMillis,
            clock);

    // when
    processor.applyConfig(initialConfig, opampClient);
    processor.applyConfig(initialConfig, opampClient);
    processor.applyConfig(updatedConfig, opampClient);
    processor.applyConfig(updatedConfig, opampClient);

    // then
    InOrder statusReports = inOrder(opampClient);
    statusReports
        .verify(opampClient)
        .setRemoteConfigStatus(
            new RemoteConfigStatus.Builder()
                .last_remote_config_hash(updatedConfigHash)
                .status(RemoteConfigStatuses.RemoteConfigStatuses_FAILED)
                .error_message("THROTTLED")
                .build());
    statusReports
        .verify(opampClient)
        .setRemoteConfigStatus(
            new RemoteConfigStatus.Builder()
                .last_remote_config_hash(updatedConfigHash)
                .status(RemoteConfigStatuses.RemoteConfigStatuses_APPLIED)
                .build());
  }

  @Test
  void shouldThrottleUpdateAfterFirstRemoteConfigFailsToParse() {
    // given
    String invalidConfigYaml =
        """
        distribution:
          splunk:
            profiling: [
        """;
    String validConfigYaml =
        """
        distribution:
          splunk:
            profiling:
              callgraphs: {}
        """;
    AgentRemoteConfig invalidConfig =
        createRemoteConfig(ByteString.encodeUtf8("invalid"), invalidConfigYaml);
    ByteString validConfigHash = ByteString.encodeUtf8("valid");
    AgentRemoteConfig validConfig = createRemoteConfig(validConfigHash, validConfigYaml);

    Clock clock = mock(Clock.class);
    when(clock.nanoTime()).thenReturn(TimeUnit.SECONDS.toNanos(1), TimeUnit.SECONDS.toNanos(2));
    RemoteConfigProcessorImpl processor =
        new RemoteConfigProcessorImpl(
            profilingSupervisor,
            snapshotProfilingSupervisor,
            effectiveConfigReporter,
            60000,
            clock);

    // when
    processor.applyConfig(invalidConfig, opampClient);
    processor.applyConfig(validConfig, opampClient);

    // then
    verify(opampClient)
        .setRemoteConfigStatus(
            new RemoteConfigStatus.Builder()
                .last_remote_config_hash(validConfigHash)
                .status(RemoteConfigStatuses.RemoteConfigStatuses_FAILED)
                .error_message("THROTTLED")
                .build());
  }

  @Test
  void shouldApplyConsecutiveUpdatesWhenThrottlingIsDisabled() {
    RemoteConfigProcessorImpl processor =
        new RemoteConfigProcessorImpl(
            profilingSupervisor, snapshotProfilingSupervisor, effectiveConfigReporter, 0);
    ByteString firstHash = ByteString.encodeUtf8("first");
    ByteString secondHash = ByteString.encodeUtf8("second");

    processor.applyConfig(createRemoteConfig(firstHash, "first-config:"), opampClient);
    processor.applyConfig(createRemoteConfig(secondHash, "second-config:"), opampClient);

    ArgumentCaptor<RemoteConfigStatus> statusCaptor =
        ArgumentCaptor.forClass(RemoteConfigStatus.class);
    verify(opampClient, times(4)).setRemoteConfigStatus(statusCaptor.capture());
    RemoteConfigStatus status = statusCaptor.getValue();
    assertThat(status.last_remote_config_hash).isEqualTo(secondHash);
    assertThat(status.status).isEqualTo(RemoteConfigStatuses.RemoteConfigStatuses_APPLIED);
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
