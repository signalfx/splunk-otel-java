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

import static io.opentelemetry.api.config.DeclarativeConfigProperties.empty;

import com.google.common.annotations.VisibleForTesting;
import com.splunk.opentelemetry.opamp.effectiveconfig.EffectiveConfigReporter;
import com.splunk.opentelemetry.profiler.ProfilerConfiguration;
import com.splunk.opentelemetry.profiler.ProfilerDeclarativeConfigurationFactory;
import com.splunk.opentelemetry.profiler.ProfilingSupervisor;
import com.splunk.opentelemetry.profiler.snapshot.SnapshotProfilingConfiguration;
import com.splunk.opentelemetry.profiler.snapshot.SnapshotProfilingDeclarativeConfigurationFactory;
import com.splunk.opentelemetry.profiler.snapshot.SnapshotProfilingSupervisor;
import io.opentelemetry.api.config.DeclarativeConfigProperties;
import io.opentelemetry.opamp.client.OpampClient;
import io.opentelemetry.sdk.autoconfigure.declarativeconfig.DeclarativeConfiguration;
import io.opentelemetry.sdk.common.Clock;
import java.io.ByteArrayInputStream;
import java.util.Map;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.annotation.Nullable;
import okio.ByteString;
import opamp.proto.AgentConfigFile;
import opamp.proto.AgentRemoteConfig;
import opamp.proto.RemoteConfigStatus;
import opamp.proto.RemoteConfigStatuses;

public class RemoteConfigProcessorImpl implements RemoteConfigProcessor {
  private static final Logger logger = Logger.getLogger(RemoteConfigProcessorImpl.class.getName());

  private static final String REMOTE_CONFIG_FILE_NAME = "splunk.remote.config";
  private static final String PROFILING_NODE_NAME = "profiling";
  private static final String ALWAYS_ON_NODE_NAME = "always_on";

  private final ProfilingSupervisor profilingSupervisor;
  private final SnapshotProfilingSupervisor snapshotProfilingSupervisor;
  private final EffectiveConfigReporter effectiveConfigReporter;
  private final Throttler throttler;

  private ByteString lastAppliedConfigHash;

  RemoteConfigProcessorImpl(
      ProfilingSupervisor profilingSupervisor,
      SnapshotProfilingSupervisor snapshotProfilingSupervisor,
      EffectiveConfigReporter effectiveConfigReporter,
      long throttlingIntervalMillis) {
    this(
        profilingSupervisor,
        snapshotProfilingSupervisor,
        effectiveConfigReporter,
        new Throttler(throttlingIntervalMillis, Clock.getDefault()));
  }

  @VisibleForTesting
  RemoteConfigProcessorImpl(
      ProfilingSupervisor profilingSupervisor,
      SnapshotProfilingSupervisor snapshotProfilingSupervisor,
      EffectiveConfigReporter effectiveConfigReporter,
      Throttler throttler) {
    this.profilingSupervisor = Objects.requireNonNull(profilingSupervisor);
    this.snapshotProfilingSupervisor = Objects.requireNonNull(snapshotProfilingSupervisor);
    this.effectiveConfigReporter = Objects.requireNonNull(effectiveConfigReporter);
    this.throttler = Objects.requireNonNull(throttler);
  }

  public void applyConfig(AgentRemoteConfig remoteConfig, OpampClient opampClient) {
    Objects.requireNonNull(opampClient);

    Map<String, AgentConfigFile> configMap = remoteConfig.config.config_map;
    AgentConfigFile configFile = configMap.get(REMOTE_CONFIG_FILE_NAME);
    if (configFile == null) {
      logger.warning(
          "Received server message with remote config, but config is missing '"
              + REMOTE_CONFIG_FILE_NAME
              + "' file. Files provided: "
              + configMap.keySet());
      return;
    }

    if (remoteConfig.config_hash.equals(lastAppliedConfigHash)) {
      logger.fine("Received remote configuration was already applied");
      reportRemoteConfigStatus(
          remoteConfig.config_hash, RemoteConfigStatuses.RemoteConfigStatuses_APPLIED, opampClient);
      return;
    }

    if (!throttler.allowAttempt()) {
      logger.info(
          () -> "Skipping remote configuration " + remoteConfig.config_hash + " due to throttling");
      return;
    }

    try {
      reportRemoteConfigStatus(
          remoteConfig.config_hash,
          RemoteConfigStatuses.RemoteConfigStatuses_APPLYING,
          opampClient);

      DeclarativeConfigProperties remoteConfigProperties =
          toDeclarativeConfigProperties(configFile);
      DeclarativeConfigProperties distributionRemoteConfigProperties =
          remoteConfigProperties
              .getStructured("distribution", empty())
              .getStructured("splunk", empty());

      // Update profiler configuration only when profiling node exists
      if (distributionRemoteConfigProperties.getPropertyKeys().contains(PROFILING_NODE_NAME)) {
        applyProfilingConfiguration(
            distributionRemoteConfigProperties.getStructured(PROFILING_NODE_NAME, empty()));
      }

      // Confirm to the OpAMP Server that remote config has been applied.
      lastAppliedConfigHash = remoteConfig.config_hash;
      reportRemoteConfigStatus(
          remoteConfig.config_hash, RemoteConfigStatuses.RemoteConfigStatuses_APPLIED, opampClient);

    } catch (Exception e) {
      logger.log(Level.WARNING, "Remote configuration not applied due to exception.", e);
      reportRemoteConfigFailure(
          remoteConfig.config_hash, "Exception occurred: " + e.getMessage(), opampClient);
    }

    // Report the current state; supervisors report again when asynchronous commands complete.
    effectiveConfigReporter.reportEffectiveConfigIfChanged();
  }

  private void applyProfilingConfiguration(DeclarativeConfigProperties profilingConfig) {
    // Prepare both updates first so a validation failure preserves the last applied configuration.
    ProfilerConfiguration alwaysOnUpdate = prepareAlwaysOnProfilingUpdate(profilingConfig);
    SnapshotProfilingConfiguration snapshotUpdate = prepareSnapshotProfilingUpdate(profilingConfig);

    if (alwaysOnUpdate != null) {
      ProfilerConfiguration.SUPPLIER.configure(alwaysOnUpdate);
      profilingSupervisor.requestReinitializeProfiling();
    }
    if (snapshotUpdate != null) {
      SnapshotProfilingConfiguration.SUPPLIER.configure(snapshotUpdate);
      snapshotProfilingSupervisor.requestReinitializeProfiling();
    }
  }

  @Nullable
  private static ProfilerConfiguration prepareAlwaysOnProfilingUpdate(
      DeclarativeConfigProperties profilingConfig) {
    if (!profilingConfig.getPropertyKeys().contains(ALWAYS_ON_NODE_NAME)) {
      // Always On Profiling is managed by profiling.always_on.cpu_profiler node so if parent
      // node is missing then there is nothing to do.
      return null;
    }

    ProfilerConfiguration receivedConfiguration =
        ProfilerDeclarativeConfigurationFactory.create(profilingConfig);

    ProfilerConfiguration currentConfiguration = ProfilerConfiguration.SUPPLIER.get();
    ProfilerConfiguration updatedConfiguration =
        currentConfiguration.toBuilder()
            .setEnabled(receivedConfiguration.isEnabled())
            .setCallStackInterval(receivedConfiguration.getCallStackInterval())
            .setLocksEnabled(receivedConfiguration.getLocksEnabled())
            .setMemoryEnabled(receivedConfiguration.getMemoryEnabled())
            .build();

    return currentConfiguration.equals(updatedConfiguration) ? null : updatedConfiguration;
  }

  @Nullable
  private static SnapshotProfilingConfiguration prepareSnapshotProfilingUpdate(
      DeclarativeConfigProperties profilingConfig) {
    SnapshotProfilingConfiguration receivedConfiguration =
        SnapshotProfilingDeclarativeConfigurationFactory.create(profilingConfig);

    SnapshotProfilingConfiguration currentConfiguration =
        SnapshotProfilingConfiguration.SUPPLIER.get();
    SnapshotProfilingConfiguration updatedConfiguration =
        currentConfiguration.toBuilder()
            .setEnabled(receivedConfiguration.isEnabled())
            .setSamplingInterval(receivedConfiguration.getSamplingInterval())
            .setSnapshotSelectionProbability(
                receivedConfiguration.getSnapshotSelectionProbability())
            .setLocksEnabled(receivedConfiguration.getLocksEnabled())
            .build();

    return currentConfiguration.equals(updatedConfiguration) ? null : updatedConfiguration;
  }

  @VisibleForTesting
  static DeclarativeConfigProperties toDeclarativeConfigProperties(AgentConfigFile configFile) {
    return DeclarativeConfiguration.toConfigProperties(
        new ByteArrayInputStream(configFile.body.toByteArray()));
  }

  private void reportRemoteConfigStatus(
      ByteString configHash, RemoteConfigStatuses status, OpampClient opampClient) {
    opampClient.setRemoteConfigStatus(
        new RemoteConfigStatus.Builder()
            .last_remote_config_hash(configHash)
            .status(status)
            .build());
  }

  private void reportRemoteConfigFailure(
      ByteString configHash, String errorMessage, OpampClient opampClient) {
    opampClient.setRemoteConfigStatus(
        new RemoteConfigStatus.Builder()
            .last_remote_config_hash(configHash)
            .error_message(errorMessage)
            .status(RemoteConfigStatuses.RemoteConfigStatuses_FAILED)
            .build());
  }
}
