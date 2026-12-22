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

import io.opentelemetry.sdk.common.Clock;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import javax.annotation.Nullable;

class Throttler {
  private final long intervalMillis;
  private final Clock clock;

  @Nullable private Long lastAllowedAttemptNanos;

  /**
   * Creates a throttler. The first attempt is allowed immediately. After that, the throttler allows
   * another attempt once the configured interval has elapsed since the last allowed attempt.
   *
   * @param intervalMillis the minimum time in milliseconds between allowed attempts, or {@code 0}
   *     to disable throttling
   * @param clock the clock used to measure elapsed time
   * @throws IllegalArgumentException if {@code intervalMillis} is negative
   * @throws NullPointerException if {@code clock} is null
   */
  Throttler(long intervalMillis, Clock clock) {
    if (intervalMillis < 0) {
      throw new IllegalArgumentException("Negative interval is not allowed");
    }
    this.intervalMillis = intervalMillis;
    this.clock = Objects.requireNonNull(clock);
  }

  boolean allowAttempt() {
    if (intervalMillis == 0) {
      return true;
    }

    long nowNanos = clock.nanoTime();
    if (lastAllowedAttemptNanos != null
        && TimeUnit.NANOSECONDS.toMillis(nowNanos - lastAllowedAttemptNanos) < intervalMillis) {
      return false;
    }

    lastAllowedAttemptNanos = nowNanos;
    return true;
  }
}
