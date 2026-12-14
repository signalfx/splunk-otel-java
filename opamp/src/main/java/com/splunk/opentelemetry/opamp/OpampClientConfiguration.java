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

public class OpampClientConfiguration {
  static final long DEFAULT_REMOTE_CONFIGURATION_THROTTLING_INTERVAL_MILLIS = 60000;

  private boolean enabled;
  private String endpoint;
  private long pollingInterval;
  private boolean remoteConfigurationEnabled;
  private long remoteConfigurationThrottlingInterval =
      DEFAULT_REMOTE_CONFIGURATION_THROTTLING_INTERVAL_MILLIS;

  private OpampClientConfiguration() {}

  public static Builder builder() {
    return new Builder();
  }

  public boolean isEnabled() {
    return enabled;
  }

  public String getEndpoint() {
    return endpoint;
  }

  public long getPollingInterval() {
    return pollingInterval;
  }

  public boolean isRemoteConfigurationEnabled() {
    return remoteConfigurationEnabled;
  }

  /** Returns the remote configuration throttling interval in milliseconds. */
  public long getRemoteConfigurationThrottlingInterval() {
    return remoteConfigurationThrottlingInterval;
  }

  @Override
  public String toString() {
    return "OpampClientConfiguration{"
        + "enabled='"
        + enabled
        + '\''
        + ", endpoint='"
        + endpoint
        + '\''
        + ", pollingInterval="
        + pollingInterval
        + '\''
        + ", remoteConfigurationEnabled="
        + remoteConfigurationEnabled
        + ", remoteConfigurationThrottlingInterval="
        + remoteConfigurationThrottlingInterval
        + '}';
  }

  public static class Builder {
    OpampClientConfiguration configuredInstance = new OpampClientConfiguration();

    private Builder() {}

    public Builder withEnabled(boolean enabled) {
      configuredInstance.enabled = enabled;
      return this;
    }

    public Builder withEndpoint(String endpoint) {
      configuredInstance.endpoint = endpoint;
      return this;
    }

    public Builder withPollingInterval(long pollingInterval) {
      configuredInstance.pollingInterval = pollingInterval;
      return this;
    }

    public Builder withRemoteConfigurationEnabled(boolean remoteConfigurationEnabled) {
      configuredInstance.remoteConfigurationEnabled = remoteConfigurationEnabled;
      return this;
    }

    public Builder withRemoteConfigurationThrottlingInterval(long intervalMillis) {
      if (intervalMillis < 0) {
        throw new IllegalArgumentException(
            "OpAMP remote configuration throttling interval must be non-negative");
      }
      configuredInstance.remoteConfigurationThrottlingInterval = intervalMillis;
      return this;
    }

    public OpampClientConfiguration build() {
      return configuredInstance;
    }
  }
}
