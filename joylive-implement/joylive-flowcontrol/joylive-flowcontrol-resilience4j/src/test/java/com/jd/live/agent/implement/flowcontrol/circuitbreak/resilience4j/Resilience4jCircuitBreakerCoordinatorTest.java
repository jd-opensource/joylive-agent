/*
 * Copyright © ${year} ${owner} (${email})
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
package com.jd.live.agent.implement.flowcontrol.circuitbreak.resilience4j;

import com.jd.live.agent.core.util.URI;
import com.jd.live.agent.governance.invoke.circuitbreak.CircuitBreakSession;
import com.jd.live.agent.governance.invoke.circuitbreak.CircuitBreakerCoordinator;
import com.jd.live.agent.governance.policy.service.circuitbreak.CircuitBreakLevel;
import com.jd.live.agent.governance.policy.service.circuitbreak.CircuitBreakPolicy;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Integration tests verifying {@link CircuitBreakerCoordinator} with the stateless
 * {@link Resilience4jCircuitBreakerFactory} adapter.
 */
public class Resilience4jCircuitBreakerCoordinatorTest {

    @Test
    void testResilience4jInstanceLifecycleProtectionAndRecovery() {
        MutableClock clock = new MutableClock(10000L);
        Resilience4jCircuitBreakerFactory factory = new Resilience4jCircuitBreakerFactory(clock, false);
        CircuitBreakerCoordinator coordinator = new CircuitBreakerCoordinator(
                type -> factory, name -> null, clock::millis, bound -> 0, 60000L, false);

        CircuitBreakPolicy policy = new CircuitBreakPolicy("r4j-inst");
        policy.supplement(() -> URI.parse("policy://r4j-inst"));
        policy.setLevel(CircuitBreakLevel.INSTANCE);
        policy.setSlidingWindowType(CircuitBreakPolicy.SLIDING_WINDOW_COUNT);
        policy.setSlidingWindowSize(2);
        policy.setMinCallsThreshold(2);
        policy.setFailureRateThreshold(50F);
        policy.setWaitDurationInOpenState(10);
        policy.setAllowedCallsInHalfOpenState(1);
        policy.setOutlierMaxPercent(50);
        policy.setRecoveryEnabled(true);
        policy.setRecoveryDuration(10000);
        policy.setRecoveryPhase(10);
        policy.setExceptions(Collections.singleton(IOException.class.getName()));
        policy.setVersion(1L);

        List<CircuitBreakPolicy> policies = Collections.singletonList(policy);
        List<String> two = Arrays.asList("ep-1", "ep-2");

        // 2 failures trip ep-1 to OPEN via real Resilience4j count-based window
        for (int i = 0; i < 2; i++) {
            CircuitBreakSession s = coordinator.enter(policies, "/api", "GET", two);
            Assertions.assertTrue(s.elect("ep-1"));
            s.onFailure(20L, new IOException("boom"));
        }

        // ep-1 is quarantined; ep-2 failures are suppressed by Protection Mode (1 + 1 > max=1)
        for (int i = 0; i < 3; i++) {
            CircuitBreakSession s = coordinator.enter(policies, "/api", "GET", two);
            Assertions.assertFalse(s.isEndpointAllowed("ep-1"));
            Assertions.assertTrue(s.isEndpointAllowed("ep-2"));
            Assertions.assertTrue(s.elect("ep-2"));
            s.onFailure(20L, new IOException("protected"));
        }
        Assertions.assertTrue(coordinator.enter(policies, "/api", "GET", two).isEndpointAllowed("ep-2"));

        // Advance virtual clock 11s -> Resilience4j transitions ep-1 OPEN -> HALF_OPEN on probe -> CLOSED + RECOVER
        clock.advanceMillis(11000L);
        CircuitBreakSession probe = coordinator.enter(policies, "/api", "GET", two);
        Assertions.assertTrue(probe.isEndpointAllowed("ep-1"));
        Assertions.assertTrue(probe.elect("ep-1"));
        probe.onSuccess(5L);

        // Verify ep-1 entered recovery ramp with weight ratio 0.1
        CircuitBreakSession recover = coordinator.enter(policies, "/api", "GET", two);
        Assertions.assertEquals(0.1d, recover.getRecoveryRatio("ep-1"), 1e-6);

        // Advance past recovery + idle expire -> recycle cleans up both engines
        clock.advanceMillis(75000L);
        Assertions.assertEquals(2, coordinator.recycle());
        coordinator.close();
    }

    @Test
    void testStatelessFactoryIsolatesInstancesAndSupportsForceOpen() {
        MutableClock clock = new MutableClock(10000L);
        Resilience4jCircuitBreakerFactory factory = new Resilience4jCircuitBreakerFactory(clock, false);

        CircuitBreakerCoordinator c1 = new CircuitBreakerCoordinator(
                type -> factory, name -> null, clock::millis, bound -> 0, 60000L, false);
        CircuitBreakerCoordinator c2 = new CircuitBreakerCoordinator(
                type -> factory, name -> null, clock::millis, bound -> 0, 60000L, false);

        CircuitBreakPolicy forceOpenPolicy = new CircuitBreakPolicy("shared-uri");
        forceOpenPolicy.supplement(() -> URI.parse("policy://shared-uri"));
        forceOpenPolicy.setLevel(CircuitBreakLevel.SERVICE);
        forceOpenPolicy.setForceOpen(true);
        forceOpenPolicy.setVersion(1L);

        CircuitBreakPolicy healthyPolicy = new CircuitBreakPolicy("shared-uri");
        healthyPolicy.supplement(() -> URI.parse("policy://shared-uri"));
        healthyPolicy.setLevel(CircuitBreakLevel.SERVICE);
        healthyPolicy.setForceOpen(false);
        healthyPolicy.setVersion(1L);

        // Same URI in two coordinators must NOT collide (no static CircuitBreakerRegistry!)
        Assertions.assertFalse(c1.enter(Collections.singletonList(forceOpenPolicy), "/a", "GET", Collections.emptyList()).isAllowed());
        Assertions.assertTrue(c2.enter(Collections.singletonList(healthyPolicy), "/a", "GET", Collections.emptyList()).isAllowed());

        c1.close();
        c2.close();
    }

    @Test
    void testInstanceForceOpenCannotBeBypassedByProtectionMode() {
        MutableClock clock = new MutableClock(10000L);
        Resilience4jCircuitBreakerFactory factory = new Resilience4jCircuitBreakerFactory(clock, false);
        CircuitBreakPolicy policy = new CircuitBreakPolicy("instance-force-open");
        policy.supplement(() -> URI.parse("policy://instance-force-open"));
        policy.setLevel(CircuitBreakLevel.INSTANCE);
        policy.setForceOpen(true);
        policy.setOutlierMaxPercent(50);

        try (CircuitBreakerCoordinator coordinator = new CircuitBreakerCoordinator(
                type -> factory, name -> null, clock::millis, bound -> 0, 60000L, false)) {
            CircuitBreakSession session = coordinator.enter(
                    Collections.singletonList(policy), "/api", "GET", Arrays.asList("ep-1", "ep-2"));

            Assertions.assertFalse(session.elect("ep-1"));
            // The second forced-open breaker exceeds the 50% quarantine cap but must still reject.
            Assertions.assertFalse(session.elect("ep-2"));
        }
    }

    /**
     * Controllable {@link Clock} for deterministic Resilience4j state-machine tests.
     */
    private static final class MutableClock extends Clock {

        private final AtomicLong millis;

        MutableClock(long initialMillis) {
            this.millis = new AtomicLong(initialMillis);
        }

        void advanceMillis(long delta) {
            millis.addAndGet(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }

        @Override
        public long millis() {
            return millis.get();
        }
    }

}
