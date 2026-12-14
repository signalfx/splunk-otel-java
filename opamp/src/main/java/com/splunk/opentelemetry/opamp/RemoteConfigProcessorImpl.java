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

import static com.splunk.opentelemetry.opamp.OpampClientConfiguration.DEFAULT_REMOTE_CONFIGURATION_THROTTLING_INTERVAL;
import static io.opentelemetry.api.incubator.config.DeclarativeConfigProperties.empty;

import com.google.common.annotations.VisibleForTesting;
import com.splunk.opentelemetry.opamp.effectiveconfig.EffectiveConfigReporter;
import com.splunk.opentelemetry.profiler.ProfilerConfiguration;
import com.splunk.opentelemetry.profiler.ProfilerDeclarativeConfigurationFactory;
import com.splunk.opentelemetry.profiler.ProfilingSupervisor;
import com.splunk.opentelemetry.profiler.snapshot.SnapshotProfilingConfiguration;
import com.splunk.opentelemetry.profiler.snapshot.SnapshotProfilingDeclarativeConfigurationFactory;
import com.splunk.opentelemetry.profiler.snapshot.SnapshotProfilingSupervisor;
import io.opentelemetry.api.incubator.config.DeclarativeConfigProperties;
import io.opentelemetry.opamp.client.OpampClient;
import io.opentelemetry.sdk.autoconfigure.declarativeconfig.DeclarativeConfiguration;
import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;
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
  private final Duration remoteConfigurationThrottlingInterval;

  private ByteString lastRemoteConfigHash;
  private Instant lastRemoteConfigTime;

  public RemoteConfigProcessorImpl(
      ProfilingSupervisor profilingSupervisor,
      SnapshotProfilingSupervisor snapshotProfilingSupervisor,
      EffectiveConfigReporter effectiveConfigReporter) {
    this(
        profilingSupervisor,
        snapshotProfilingSupervisor,
        effectiveConfigReporter,
        DEFAULT_REMOTE_CONFIGURATION_THROTTLING_INTERVAL);
  }

  RemoteConfigProcessorImpl(
      ProfilingSupervisor profilingSupervisor,
      SnapshotProfilingSupervisor snapshotProfilingSupervisor,
      EffectiveConfigReporter effectiveConfigReporter,
      Duration remoteConfigurationThrottlingInterval) {
    this.profilingSupervisor = Objects.requireNonNull(profilingSupervisor);
    this.snapshotProfilingSupervisor = Objects.requireNonNull(snapshotProfilingSupervisor);
    this.effectiveConfigReporter = Objects.requireNonNull(effectiveConfigReporter);
    this.remoteConfigurationThrottlingInterval =
        Objects.requireNonNull(remoteConfigurationThrottlingInterval);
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

    if (remoteConfig.config_hash.equals(lastRemoteConfigHash)) {
      // Just in case, confirm once again that remote config has been applied.
      reportRemoteConfigStatus(
          remoteConfig.config_hash, RemoteConfigStatuses.RemoteConfigStatuses_APPLIED, opampClient);
      return;
    }

    if (shouldThrottleRemoteConfig()) {
      reportRemoteConfigFailure(remoteConfig.config_hash, "THROTTLED", opampClient);
      return;
    }
    lastRemoteConfigTime = Instant.now();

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
        applyAlwaysOnProfilingConfiguration(distributionRemoteConfigProperties);
        applySnapshotProfilingConfiguration(distributionRemoteConfigProperties);
      }

      // Confirm to the OpAMP Server that remote config has been applied.
      lastRemoteConfigHash = remoteConfig.config_hash;
      reportRemoteConfigStatus(
          lastRemoteConfigHash, RemoteConfigStatuses.RemoteConfigStatuses_APPLIED, opampClient);

    } catch (Exception e) {
      logger.log(Level.WARNING, "Remote configuration not applied due to exception.", e);
      reportRemoteConfigFailure(
          remoteConfig.config_hash, "Exception occurred: " + e.getMessage(), opampClient);
    }

    // Report the current state; supervisors report again when asynchronous commands complete.
    effectiveConfigReporter.reportEffectiveConfigIfChanged();
  }

  private boolean shouldThrottleRemoteConfig() {
    if (lastRemoteConfigTime == null || remoteConfigurationThrottlingInterval.isZero()) {
      return false;
    }
    return Duration.between(lastRemoteConfigTime, Instant.now())
            .compareTo(remoteConfigurationThrottlingInterval)
        < 0;
  }

  private void applyAlwaysOnProfilingConfiguration(
      DeclarativeConfigProperties distributionRemoteConfigProperties) {
    DeclarativeConfigProperties profilingConfig =
        distributionRemoteConfigProperties.getStructured(PROFILING_NODE_NAME, empty());
    if (!profilingConfig.getPropertyKeys().contains(ALWAYS_ON_NODE_NAME)) {
      // Always On Profiling is managed by profiling.always_on.cpu_profiler node so if parent
      // node is missing then there is nothing to do.
      return;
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

    if (!currentConfiguration.equals(updatedConfiguration)) {
      ProfilerConfiguration.SUPPLIER.configure(updatedConfiguration);
      profilingSupervisor.requestReinitializeProfiling();
    }
  }

  private void applySnapshotProfilingConfiguration(
      DeclarativeConfigProperties distributionRemoteConfigProperties) {
    SnapshotProfilingConfiguration receivedConfiguration =
        SnapshotProfilingDeclarativeConfigurationFactory.create(
            distributionRemoteConfigProperties.getStructured(PROFILING_NODE_NAME, empty()));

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

    if (!currentConfiguration.equals(updatedConfiguration)) {
      SnapshotProfilingConfiguration.SUPPLIER.configure(updatedConfiguration);
      snapshotProfilingSupervisor.requestReinitializeProfiling();
    }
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
