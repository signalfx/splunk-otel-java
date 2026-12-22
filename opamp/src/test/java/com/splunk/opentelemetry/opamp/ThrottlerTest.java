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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.opentelemetry.sdk.common.Clock;
import io.opentelemetry.sdk.testing.time.TestClock;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ThrottlerTest {
  @Test
  void shouldAllowNextAttemptWhenOriginalIntervalElapses() {
    long intervalMillis = 1000;
    TestClock clock = TestClock.create();
    Throttler throttler = new Throttler(intervalMillis, clock);

    assertThat(throttler.allowAttempt()).as("first attempt").isTrue();

    clock.advance(intervalMillis - 1, TimeUnit.MILLISECONDS);
    assertThat(throttler.allowAttempt()).as("attempt before the interval elapses").isFalse();

    clock.advance(1, TimeUnit.MILLISECONDS);
    assertThat(throttler.allowAttempt()).as("attempt at the end of the original interval").isTrue();
    assertThat(throttler.allowAttempt()).as("immediate attempt in the next interval").isFalse();
  }

  @Test
  void shouldAllowConsecutiveAttemptsWhenThrottlingIsDisabled() {
    Throttler throttler = new Throttler(0, TestClock.create());

    assertThat(throttler.allowAttempt()).isTrue();
    assertThat(throttler.allowAttempt()).isTrue();
  }

  @Test
  void shouldStartIntervalAtMinimumClockReading() {
    Clock clock = mock(Clock.class);
    when(clock.nanoTime()).thenReturn(Long.MIN_VALUE);
    Throttler throttler = new Throttler(1000, clock);

    assertThat(throttler.allowAttempt()).isTrue();
    assertThat(throttler.allowAttempt()).isFalse();
  }
}
