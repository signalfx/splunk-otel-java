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

import static java.util.Objects.requireNonNull;

import com.google.common.annotations.VisibleForTesting;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.config.DeclarativeConfigProperties;
import io.opentelemetry.javaagent.extension.instrumentation.internal.AgentDistributionConfig;
import java.util.concurrent.atomic.AtomicReference;
import javax.annotation.Nullable;

/** Owns JMX collection across startup and synchronous remote configuration updates. */
public class JmxMetricInsightSupervisor implements AutoCloseable {
  private static final AtomicReference<JmxMetricInsightSupervisor> instance =
      new AtomicReference<>();

  private final JmxMetricsService metricsService;
  private final boolean enabled;
  @Nullable private DeclarativeConfigProperties configuration;
  private boolean closed;

  @VisibleForTesting
  JmxMetricInsightSupervisor(
      JmxMetricsService metricsService,
      @Nullable DeclarativeConfigProperties startupConfiguration) {
    this.metricsService = requireNonNull(metricsService, "metricsService");
    enabled = AgentDistributionConfig.get().isInstrumentationEnabled("jmx");
    configuration = startupConfiguration;
  }

  public static JmxMetricInsightSupervisor initialize(
      OpenTelemetry openTelemetry, @Nullable DeclarativeConfigProperties startupConfiguration) {
    return initialize(new JmxMetricsService(openTelemetry), startupConfiguration);
  }

  @VisibleForTesting
  static JmxMetricInsightSupervisor initialize(
      JmxMetricsService metricsService,
      @Nullable DeclarativeConfigProperties startupConfiguration) {
    JmxMetricInsightSupervisor supervisor =
        new JmxMetricInsightSupervisor(metricsService, startupConfiguration);
    if (!instance.compareAndSet(null, supervisor)) {
      throw new IllegalStateException("JMX supervisor is already initialized");
    }
    return supervisor;
  }

  /** Returns the supervisor published by the JMX startup listener before OpAMP starts. */
  public static JmxMetricInsightSupervisor getInstance() {
    JmxMetricInsightSupervisor supervisor = instance.get();
    if (supervisor == null) {
      throw new IllegalStateException("JMX supervisor is not initialized");
    }
    return supervisor;
  }

  /** Returns whether this supervisor permits JMX collection. */
  public synchronized boolean isEnabled() {
    return enabled && configuration != null;
  }

  /** Starts collection if JMX was enabled at startup and a configuration is present. */
  public synchronized void start() {
    checkOpen();
    if (isEnabled()) {
      metricsService.start(configuration);
    }
  }

  /**
   * Replaces the current configuration with a complete {@code instrumentation/development.java.jmx}
   * node. Omitted settings use their defaults. An empty node resets collection to defaults.
   *
   * <p>Invalid inline rules and rule file load failures cause an exception and leave the previous
   * collection active.
   */
  public synchronized void applyConfiguration(DeclarativeConfigProperties update) throws Exception {
    checkOpen();
    if (!enabled) {
      throw new IllegalStateException("JMX instrumentation was disabled at agent startup");
    }
    if (configuration == null) {
      throw new IllegalStateException("Remote JMX updates require a JMX startup configuration");
    }

    metricsService.reconfigure(requireNonNull(update, "update"));
    configuration = update;
  }

  @Override
  public synchronized void close() throws Exception {
    if (closed) {
      return;
    }
    try {
      metricsService.close();
    } finally {
      closed = true;
      instance.compareAndSet(this, null);
    }
  }

  private void checkOpen() {
    if (closed) {
      throw new IllegalStateException("JMX supervisor is closed");
    }
  }
}
