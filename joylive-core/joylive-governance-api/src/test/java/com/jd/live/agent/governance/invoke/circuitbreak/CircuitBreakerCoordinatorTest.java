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
package com.jd.live.agent.governance.invoke.circuitbreak;

import com.jd.live.agent.bootstrap.exception.RejectException.RejectCircuitBreakException;
import com.jd.live.agent.core.util.URI;
import com.jd.live.agent.governance.exception.ServiceError;
import com.jd.live.agent.governance.policy.service.circuitbreak.CircuitBreakLevel;
import com.jd.live.agent.governance.policy.service.circuitbreak.CircuitBreakPolicy;
import com.jd.live.agent.governance.policy.service.circuitbreak.DegradeConfig;
import com.jd.live.agent.governance.policy.service.exception.ErrorParser;
import com.jd.live.agent.governance.policy.service.exception.ErrorParserPolicy;
import com.jd.live.agent.governance.response.AbstractServiceResponse;
import com.jd.live.agent.governance.response.ServiceResponse;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Deterministic in-process unit tests for {@link CircuitBreakerCoordinator}.
 */
public class CircuitBreakerCoordinatorTest {

    @Test
    void testPassThroughWhenNoPoliciesOrNoFactory() {
        AtomicLong clock = new AtomicLong(1000L);
        CircuitBreakerCoordinator coordinator = new CircuitBreakerCoordinator(
                type -> null, name -> null, clock::get, bound -> 0, 60000L, false);

        CircuitBreakSession empty = coordinator.enter(Collections.emptyList(), "/a", "GET", Arrays.asList("ep-1"));
        Assertions.assertTrue(empty.isAllowed());
        Assertions.assertNull(empty.getRejectedPolicy());
        Assertions.assertFalse(empty.hasEndpointAdjustments());
        Assertions.assertTrue(empty.isEndpointAllowed("ep-1"));
        Assertions.assertTrue(empty.elect("ep-1"));
        empty.onSuccess(10L);

        CircuitBreakPolicy policy = createPolicy("p-no-factory", CircuitBreakLevel.SERVICE, 1L);
        CircuitBreakSession noFactory = coordinator.enter(Collections.singletonList(policy), "/a", "GET", Arrays.asList("ep-1"));
        Assertions.assertTrue(noFactory.isAllowed());
        Assertions.assertTrue(noFactory.elect("ep-1"));
        noFactory.onFailure(10L, new IOException("boom"));
    }

    @Test
    void testServiceAndApiCircuitBreakingWithAtomicRollback() {
        AtomicLong clock = new AtomicLong(1000L);
        InMemoryCircuitBreakerFactory factory = new InMemoryCircuitBreakerFactory(clock::get);
        CircuitBreakerCoordinator coordinator = new CircuitBreakerCoordinator(
                type -> factory, name -> null, clock::get, bound -> 0, 60000L, false);

        CircuitBreakPolicy servicePolicy = createPolicy("svc-p", CircuitBreakLevel.SERVICE, 1L);
        servicePolicy.setMinCallsThreshold(5);

        CircuitBreakPolicy apiPolicy = createPolicy("api-p", CircuitBreakLevel.API, 1L);
        apiPolicy.setMinCallsThreshold(2);
        DegradeConfig degrade = new DegradeConfig();
        degrade.setResponseCode(200);
        degrade.setResponseBody("degraded");
        apiPolicy.setDegradeConfig(degrade);

        List<CircuitBreakPolicy> policies = Arrays.asList(servicePolicy, apiPolicy);

        // 2 failures trip apiPolicy (threshold 2), while servicePolicy (threshold 5) remains CLOSED.
        for (int i = 0; i < 2; i++) {
            CircuitBreakSession session = coordinator.enter(policies, "/orders", "POST", Collections.singletonList("ep-1"));
            Assertions.assertTrue(session.isAllowed());
            session.onFailure(20L, new IOException("fail"));
        }

        InMemoryCircuitBreaker serviceBreaker = factory.find("policy://svc-p");
        Assertions.assertNotNull(serviceBreaker);
        int releasesBefore = serviceBreaker.releases.get();

        // Next enter acquires servicePolicy first, then fails on OPEN apiPolicy -> must roll back servicePolicy!
        CircuitBreakSession rejected = coordinator.enter(policies, "/orders", "POST", Collections.singletonList("ep-1"));
        Assertions.assertFalse(rejected.isAllowed());
        Assertions.assertSame(apiPolicy, rejected.getRejectedPolicy());
        Assertions.assertSame(degrade, rejected.getRejectedPolicy().getDegradeConfig());
        Assertions.assertEquals(releasesBefore + 1, serviceBreaker.releases.get());
        Assertions.assertFalse(rejected.elect("ep-1"));

        // A different API path under the same apiPolicy stays unaffected and allowed.
        CircuitBreakSession otherPath = coordinator.enter(policies, "/health", "GET", Collections.singletonList("ep-1"));
        Assertions.assertTrue(otherPath.isAllowed());
        otherPath.onSuccess(5L);
    }

    @Test
    void testServiceRecoveryRampSampling() {
        AtomicLong clock = new AtomicLong(1000L);
        AtomicInteger roll = new AtomicInteger(0);
        InMemoryCircuitBreakerFactory factory = new InMemoryCircuitBreakerFactory(clock::get);
        CircuitBreakerCoordinator coordinator = new CircuitBreakerCoordinator(
                type -> factory, name -> null, clock::get, bound -> roll.get(), 60000L, false);

        CircuitBreakPolicy policy = createPolicy("svc-ramp", CircuitBreakLevel.SERVICE, 1L);
        policy.setMinCallsThreshold(1);
        policy.setWaitDurationInOpenState(10);
        policy.setAllowedCallsInHalfOpenState(1);
        policy.setRecoveryEnabled(true);
        policy.setRecoveryDuration(10000);
        policy.setRecoveryPhase(10);

        List<CircuitBreakPolicy> policies = Collections.singletonList(policy);

        // Trip OPEN
        CircuitBreakSession s1 = coordinator.enter(policies, "/pay", "POST", Collections.emptyList());
        Assertions.assertTrue(s1.isAllowed());
        s1.onFailure(10L, new IOException("err"));

        Assertions.assertFalse(coordinator.enter(policies, "/pay", "POST", Collections.emptyList()).isAllowed());

        // Advance past 10s OPEN -> HALF_OPEN probe succeeds -> enters RECOVER ramp (phase 1 = 0.1)
        clock.addAndGet(10001L);
        CircuitBreakSession probe = coordinator.enter(policies, "/pay", "POST", Collections.emptyList());
        Assertions.assertTrue(probe.isAllowed());
        probe.onSuccess(5L);

        // At t=0 into recovery, ratio = 0.1 -> threshold = 1000
        roll.set(1000);
        CircuitBreakSession blockedByRamp = coordinator.enter(policies, "/pay", "POST", Collections.emptyList());
        Assertions.assertFalse(blockedByRamp.isAllowed());
        Assertions.assertSame(policy, blockedByRamp.getRejectedPolicy());

        roll.set(999);
        CircuitBreakSession allowedByRamp = coordinator.enter(policies, "/pay", "POST", Collections.emptyList());
        Assertions.assertTrue(allowedByRamp.isAllowed());
        allowedByRamp.onSuccess(5L);

        // After recoveryDuration (10s) expires, all requests pass regardless of random roll.
        clock.addAndGet(10000L);
        roll.set(9999);
        CircuitBreakSession full = coordinator.enter(policies, "/pay", "POST", Collections.emptyList());
        Assertions.assertTrue(full.isAllowed());
        full.onSuccess(5L);
    }

    @Test
    void testInstanceFullLifecycleAndRecoveryWeightRatio() {
        AtomicLong clock = new AtomicLong(1000L);
        AtomicInteger roll = new AtomicInteger(0);
        InMemoryCircuitBreakerFactory factory = new InMemoryCircuitBreakerFactory(clock::get);
        CircuitBreakerCoordinator coordinator = new CircuitBreakerCoordinator(
                type -> factory, name -> null, clock::get, bound -> roll.get(), 60000L, false);

        CircuitBreakPolicy policy = createPolicy("inst-life", CircuitBreakLevel.INSTANCE, 1L);
        policy.setMinCallsThreshold(2);
        policy.setWaitDurationInOpenState(10);
        policy.setAllowedCallsInHalfOpenState(1);
        policy.setOutlierMaxPercent(50);
        policy.setRecoveryEnabled(true);
        policy.setRecoveryDuration(10000);
        policy.setRecoveryPhase(10);

        List<CircuitBreakPolicy> policies = Collections.singletonList(policy);
        List<String> candidates = Arrays.asList("ep-1", "ep-2");

        // Steady healthy fast path: no endpoint adjustments
        CircuitBreakSession initial = coordinator.enter(policies, "/a", "GET", candidates);
        Assertions.assertFalse(initial.hasEndpointAdjustments());
        Assertions.assertTrue(initial.elect("ep-1"));
        initial.onFailure(20L, new IOException("err1"));

        CircuitBreakSession second = coordinator.enter(policies, "/a", "GET", candidates);
        Assertions.assertTrue(second.elect("ep-1"));
        second.onFailure(20L, new IOException("err2"));

        // Now ep-1 is OPEN (quarantined)
        CircuitBreakSession duringOpen = coordinator.enter(policies, "/a", "GET", candidates);
        Assertions.assertTrue(duringOpen.hasEndpointAdjustments());
        Assertions.assertFalse(duringOpen.isEndpointAllowed("ep-1"));
        Assertions.assertTrue(duringOpen.isEndpointAllowed("ep-2"));
        Assertions.assertFalse(duringOpen.elect("ep-1"));
        Assertions.assertTrue(duringOpen.elect("ep-2"));
        duringOpen.onSuccess(5L);

        // Advance past 10s OPEN -> ep-1 is eligible for HALF_OPEN probe
        clock.addAndGet(10001L);
        CircuitBreakSession halfOpen = coordinator.enter(policies, "/a", "GET", candidates);
        Assertions.assertTrue(halfOpen.isEndpointAllowed("ep-1"));
        Assertions.assertTrue(halfOpen.elect("ep-1"));
        halfOpen.onSuccess(5L);

        // Advance 2s into 10s recovery (phase 3 of 10 -> 0.3)
        clock.addAndGet(2000L);
        CircuitBreakSession recovering = coordinator.enter(policies, "/a", "GET", candidates);
        Assertions.assertTrue(recovering.hasEndpointAdjustments());
        Assertions.assertTrue(recovering.isEndpointAllowed("ep-1"));
        Assertions.assertEquals(0.3d, recovering.getRecoveryRatio("ep-1"), 1e-6);
        Assertions.assertNull(recovering.getRecoveryRatio("ep-2"));

        // Recovery ramp gating during elect()
        roll.set(3000);
        Assertions.assertFalse(recovering.elect("ep-1"));
        roll.set(2999);
        Assertions.assertTrue(recovering.elect("ep-1"));
        recovering.onSuccess(5L);

        // After recovery finishes, no adjustments needed again
        clock.addAndGet(8001L);
        CircuitBreakSession closed = coordinator.enter(policies, "/a", "GET", candidates);
        Assertions.assertNull(closed.getRecoveryRatio("ep-1"));
        Assertions.assertFalse(closed.hasEndpointAdjustments());
    }

    @Test
    void testProtectionModeBoundariesSnapshotDenominatorAndShrink() {
        AtomicLong clock = new AtomicLong(1000L);
        InMemoryCircuitBreakerFactory factory = new InMemoryCircuitBreakerFactory(clock::get);
        CircuitBreakerCoordinator coordinator = new CircuitBreakerCoordinator(
                type -> factory, name -> null, clock::get, bound -> 0, 60000L, false);

        // Case 1: 50% on 1 candidate -> max = floor(0.5) = 0 -> new errors suppressed, endpoint never quarantined
        CircuitBreakPolicy single50 = createPolicy("single-50", CircuitBreakLevel.INSTANCE, 1L);
        single50.setMinCallsThreshold(1);
        single50.setOutlierMaxPercent(50);

        CircuitBreakSession s1 = coordinator.enter(Collections.singletonList(single50), "/a", "GET", Collections.singletonList("ep-1"));
        Assertions.assertTrue(s1.elect("ep-1"));
        s1.onFailure(10L, new IOException("fail"));
        InMemoryCircuitBreaker singleBreaker = factory.find("policy://single-50?endpoint=ep-1");
        Assertions.assertEquals(CircuitBreakerState.CLOSED, singleBreaker.getState());
        Assertions.assertEquals(1, singleBreaker.releases.get());
        Assertions.assertEquals(0, singleBreaker.errors.get());

        // Case 2: 100% on 1 candidate -> max = floor(1.0) = 1 -> 1/1 IS quarantined, NOT protected
        CircuitBreakPolicy single100 = createPolicy("single-100", CircuitBreakLevel.INSTANCE, 1L);
        single100.setMinCallsThreshold(1);
        single100.setOutlierMaxPercent(100);

        CircuitBreakSession s2 = coordinator.enter(Collections.singletonList(single100), "/a", "GET", Collections.singletonList("ep-1"));
        Assertions.assertTrue(s2.elect("ep-1"));
        s2.onFailure(10L, new IOException("fail"));
        CircuitBreakSession after100 = coordinator.enter(Collections.singletonList(single100), "/a", "GET", Collections.singletonList("ep-1"));
        Assertions.assertFalse(after100.isEndpointAllowed("ep-1"));
        Assertions.assertFalse(after100.elect("ep-1"));

        // Case 3: 50% on 4 candidates (max=2) -> trip ep-1 and ep-2; ep-3 failure suppressed by snapshot denominator;
        // then shrink cluster to 3 candidates (max=1, quarantined=2 > 1) -> Protection Mode lets OPEN endpoints pass!
        CircuitBreakPolicy p50 = createPolicy("cluster-50", CircuitBreakLevel.INSTANCE, 1L);
        p50.setMinCallsThreshold(1);
        p50.setOutlierMaxPercent(50);
        List<CircuitBreakPolicy> p50List = Collections.singletonList(p50);
        List<String> four = Arrays.asList("ep-1", "ep-2", "ep-3", "ep-4");

        for (String bad : Arrays.asList("ep-1", "ep-2")) {
            CircuitBreakSession s = coordinator.enter(p50List, "/a", "GET", four);
            Assertions.assertTrue(s.elect(bad));
            s.onFailure(10L, new IOException("boom"));
        }

        // With 4 candidates, ep-1 and ep-2 excluded, ep-3 and ep-4 survive; ep-3 error must be suppressed (2+1 > 2)
        CircuitBreakSession withFour = coordinator.enter(p50List, "/a", "GET", four);
        Assertions.assertFalse(withFour.isEndpointAllowed("ep-1"));
        Assertions.assertFalse(withFour.isEndpointAllowed("ep-2"));
        Assertions.assertTrue(withFour.isEndpointAllowed("ep-3"));
        Assertions.assertTrue(withFour.elect("ep-3"));
        withFour.onFailure(10L, new IOException("boom-3"));
        Assertions.assertEquals(CircuitBreakerState.CLOSED, factory.find("policy://cluster-50?endpoint=ep-3").getState());

        // Now cluster shrinks to 3 candidates (max = floor(3 * 0.5) = 1 < quarantined=2) -> Protection Mode active!
        List<String> shrunk = Arrays.asList("ep-1", "ep-2", "ep-3");
        CircuitBreakSession protectedSession = coordinator.enter(p50List, "/a", "GET", shrunk);
        Assertions.assertTrue(protectedSession.isEndpointAllowed("ep-1"));
        Assertions.assertTrue(protectedSession.isEndpointAllowed("ep-2"));
        InMemoryCircuitBreaker ep1Breaker = factory.find("policy://cluster-50?endpoint=ep-1");
        int ep1ReleasesBefore = ep1Breaker.releases.get();
        Assertions.assertTrue(protectedSession.elect("ep-1"));
        // Canceling a protection-bypassed acquisition must NOT over-release the underlying engine.
        protectedSession.cancel();
        Assertions.assertEquals(ep1ReleasesBefore, ep1Breaker.releases.get());
    }

    @Test
    void testHalfOpenProbeFailureNotSuppressedByProtectionMode() {
        AtomicLong clock = new AtomicLong(1000L);
        InMemoryCircuitBreakerFactory factory = new InMemoryCircuitBreakerFactory(clock::get);
        CircuitBreakerCoordinator coordinator = new CircuitBreakerCoordinator(
                type -> factory, name -> null, clock::get, bound -> 0, 60000L, false);

        CircuitBreakPolicy policy = createPolicy("probe-p", CircuitBreakLevel.INSTANCE, 1L);
        policy.setMinCallsThreshold(1);
        policy.setWaitDurationInOpenState(10);
        policy.setAllowedCallsInHalfOpenState(1);
        policy.setOutlierMaxPercent(50);

        List<CircuitBreakPolicy> policies = Collections.singletonList(policy);
        List<String> two = Arrays.asList("ep-1", "ep-2");

        // Trip ep-1 -> OPEN
        CircuitBreakSession s1 = coordinator.enter(policies, "/a", "GET", two);
        Assertions.assertTrue(s1.elect("ep-1"));
        s1.onFailure(10L, new IOException("boom"));
        Assertions.assertFalse(coordinator.enter(policies, "/a", "GET", two).isEndpointAllowed("ep-1"));

        // Advance past OPEN wait -> ep-1 becomes HALF_OPEN.
        // Even if the cluster shrunk to 1 candidate (max = 0), ep-1's own HALF_OPEN probe failure MUST be recorded!
        clock.addAndGet(10001L);
        CircuitBreakSession probe = coordinator.enter(policies, "/a", "GET", Collections.singletonList("ep-1"));
        Assertions.assertTrue(probe.isEndpointAllowed("ep-1"));
        Assertions.assertTrue(probe.elect("ep-1"));
        probe.onFailure(10L, new IOException("still broken"));

        InMemoryCircuitBreaker breaker = factory.find("policy://probe-p?endpoint=ep-1");
        Assertions.assertEquals(CircuitBreakerState.OPEN, breaker.getState());
        Assertions.assertFalse(coordinator.enter(policies, "/a", "GET", two).isEndpointAllowed("ep-1"));
    }

    @Test
    void testElectRetryLoopRollbackPreservesServicePermit() {
        AtomicLong clock = new AtomicLong(1000L);
        InMemoryCircuitBreakerFactory factory = new InMemoryCircuitBreakerFactory(clock::get);
        CircuitBreakerCoordinator coordinator = new CircuitBreakerCoordinator(
                type -> factory, name -> null, clock::get, bound -> 0, 60000L, false);

        CircuitBreakPolicy svcPolicy = createPolicy("svc-keep", CircuitBreakLevel.SERVICE, 1L);
        CircuitBreakPolicy inst1 = createPolicy("inst-1", CircuitBreakLevel.INSTANCE, 1L);
        inst1.setMinCallsThreshold(5);
        CircuitBreakPolicy inst2 = createPolicy("inst-2", CircuitBreakLevel.INSTANCE, 1L);
        inst2.setMinCallsThreshold(1);
        inst2.setOutlierMaxPercent(50);

        List<CircuitBreakPolicy> policies = Arrays.asList(svcPolicy, inst1, inst2);
        List<String> two = Arrays.asList("ep-1", "ep-2");

        // Trip inst2 on ep-1
        CircuitBreakSession setup = coordinator.enter(policies, "/a", "GET", two);
        Assertions.assertTrue(setup.elect("ep-1"));
        setup.onFailure(10L, new IOException("err"));

        // New call: elect("ep-1") acquires inst1(ep-1) then fails on OPEN inst2(ep-1) -> rolls back inst1(ep-1)
        // while keeping svcPolicy permit intact; then elect("ep-2") succeeds and records success on svcPolicy + ep-2.
        CircuitBreakSession retrySession = coordinator.enter(policies, "/a", "GET", two);
        Assertions.assertTrue(retrySession.isAllowed());

        InMemoryCircuitBreaker inst1Ep1 = factory.find("policy://inst-1?endpoint=ep-1");
        InMemoryCircuitBreaker svcBreaker = factory.find("policy://svc-keep");
        int inst1ReleasesBefore = inst1Ep1.releases.get();
        int svcReleasesBefore = svcBreaker.releases.get();

        Assertions.assertFalse(retrySession.elect("ep-1"));
        Assertions.assertEquals(inst1ReleasesBefore + 1, inst1Ep1.releases.get());
        Assertions.assertEquals(svcReleasesBefore, svcBreaker.releases.get());

        Assertions.assertTrue(retrySession.elect("ep-2"));
        retrySession.onSuccess(12L);

        Assertions.assertEquals(1, svcBreaker.successes.get());
        Assertions.assertEquals(1, factory.find("policy://inst-1?endpoint=ep-2").successes.get());
        Assertions.assertEquals(1, factory.find("policy://inst-2?endpoint=ep-2").successes.get());
    }

    @Test
    void testResponseErrorMatchingRejectExceptionAndIdempotency() {
        AtomicLong clock = new AtomicLong(1000L);
        InMemoryCircuitBreakerFactory factory = new InMemoryCircuitBreakerFactory(clock::get);
        ErrorParser dummyParser = (expr, result) -> result == null ? null : result.toString();
        CircuitBreakerCoordinator coordinator = new CircuitBreakerCoordinator(
                type -> factory, name -> "dummy".equals(name) ? dummyParser : null, clock::get, bound -> 0, 60000L, false);

        CircuitBreakPolicy policy = createPolicy("resp-p", CircuitBreakLevel.SERVICE, 1L);
        policy.setMinCallsThreshold(1);
        policy.setErrorCodes(Collections.singleton("500"));
        ErrorParserPolicy codePolicy = new ErrorParserPolicy();
        codePolicy.setParser("dummy");
        codePolicy.setExpression("$.code");
        policy.setCodePolicy(codePolicy);

        List<CircuitBreakPolicy> policies = Collections.singletonList(policy);

        // Response body parsed as "500" -> recorded as error -> trips breaker
        CircuitBreakSession s1 = coordinator.enter(policies, "/a", "GET", Collections.emptyList());
        ServiceResponse errorResp = new StubServiceResponse("200", "500", null);
        s1.onSuccess(15L, errorResp, null);
        // Second call is idempotent no-op
        s1.onSuccess(15L, errorResp, null);
        s1.onFailure(15L, new IOException("ignored"));

        InMemoryCircuitBreaker breaker = factory.find("policy://resp-p");
        Assertions.assertEquals(1, breaker.errors.get());
        Assertions.assertEquals(CircuitBreakerState.OPEN, breaker.getState());

        // RejectCircuitBreakException releases permit without recording error/success
        CircuitBreakPolicy p2 = createPolicy("reject-p", CircuitBreakLevel.SERVICE, 1L);
        CircuitBreakSession s2 = coordinator.enter(Collections.singletonList(p2), "/a", "GET", Collections.emptyList());
        s2.onFailure(5L, new RejectCircuitBreakException("rejected upstream"));
        InMemoryCircuitBreaker b2 = factory.find("policy://reject-p");
        Assertions.assertEquals(1, b2.releases.get());
        Assertions.assertEquals(0, b2.errors.get());
        Assertions.assertEquals(0, b2.successes.get());
    }

    @Test
    void testPolicyVersionUpgradeAndSameVersionReuse() {
        AtomicLong clock = new AtomicLong(1000L);
        InMemoryCircuitBreakerFactory factory = new InMemoryCircuitBreakerFactory(clock::get);
        CircuitBreakerCoordinator coordinator = new CircuitBreakerCoordinator(
                type -> factory, name -> null, clock::get, bound -> 0, 60000L, false);

        CircuitBreakPolicy v1 = createPolicy("ver-p", CircuitBreakLevel.INSTANCE, 1L);
        v1.setMinCallsThreshold(1);
        v1.setOutlierMaxPercent(100);
        List<String> candidates = Collections.singletonList("ep-1");

        CircuitBreakSession s1 = coordinator.enter(Collections.singletonList(v1), "/a", "GET", candidates);
        Assertions.assertTrue(s1.elect("ep-1"));
        s1.onFailure(10L, new IOException("boom"));
        InMemoryCircuitBreaker v1Breaker = factory.find("policy://ver-p?endpoint=ep-1");
        Assertions.assertFalse(v1Breaker.closed);

        // New policy object with SAME version 1 reuses existing runtime and quarantine state (no policy.exchange needed!)
        CircuitBreakPolicy v1Rebuilt = createPolicy("ver-p", CircuitBreakLevel.INSTANCE, 1L);
        v1Rebuilt.setMinCallsThreshold(1);
        v1Rebuilt.setOutlierMaxPercent(100);
        CircuitBreakSession s1Again = coordinator.enter(Collections.singletonList(v1Rebuilt), "/a", "GET", candidates);
        Assertions.assertFalse(s1Again.isEndpointAllowed("ep-1"));
        Assertions.assertFalse(v1Breaker.closed);

        // Upgraded version 2 closes old engine and clears stale quarantine
        CircuitBreakPolicy v2 = createPolicy("ver-p", CircuitBreakLevel.INSTANCE, 2L);
        v2.setMinCallsThreshold(1);
        v2.setOutlierMaxPercent(100);
        CircuitBreakSession s2 = coordinator.enter(Collections.singletonList(v2), "/a", "GET", candidates);
        Assertions.assertTrue(v1Breaker.closed);
        Assertions.assertTrue(s2.isEndpointAllowed("ep-1"));
        Assertions.assertTrue(s2.elect("ep-1"));
        s2.onSuccess(5L);
    }

    @Test
    void testRecycleEvictsOnlyExpiredIdleClosedEngines() {
        AtomicLong clock = new AtomicLong(1000L);
        InMemoryCircuitBreakerFactory factory = new InMemoryCircuitBreakerFactory(clock::get);
        CircuitBreakerCoordinator coordinator = new CircuitBreakerCoordinator(
                type -> factory, name -> null, clock::get, bound -> 0, 60000L, false);

        CircuitBreakPolicy policy = createPolicy("rec-p", CircuitBreakLevel.INSTANCE, 1L);
        policy.setMinCallsThreshold(1);
        policy.setWaitDurationInOpenState(100);
        policy.setOutlierMaxPercent(100);
        List<CircuitBreakPolicy> policies = Collections.singletonList(policy);
        List<String> candidates = Arrays.asList("ep-open", "ep-idle", "ep-active");

        // ep-open trips to OPEN
        CircuitBreakSession sOpen = coordinator.enter(policies, "/a", "GET", candidates);
        Assertions.assertTrue(sOpen.elect("ep-open"));
        sOpen.onFailure(10L, new IOException("err"));

        // ep-idle stays CLOSED
        CircuitBreakSession sIdle = coordinator.enter(policies, "/a", "GET", candidates);
        Assertions.assertTrue(sIdle.elect("ep-idle"));
        sIdle.onSuccess(5L);

        // Advance 40s and access ep-active (not expired yet at t + 61s)
        clock.addAndGet(40000L);
        CircuitBreakSession sActive = coordinator.enter(policies, "/a", "GET", candidates);
        Assertions.assertTrue(sActive.elect("ep-active"));
        sActive.onSuccess(5L);

        // Advance another 25s (total 65s since ep-idle/ep-open; 25s since ep-active)
        clock.addAndGet(25000L);
        int recycled = coordinator.recycle();
        Assertions.assertEquals(1, recycled);
        Assertions.assertTrue(factory.find("policy://rec-p?endpoint=ep-idle").closed);
        Assertions.assertFalse(factory.find("policy://rec-p?endpoint=ep-open").closed);
        Assertions.assertFalse(factory.find("policy://rec-p?endpoint=ep-active").closed);

        // close() cleans up all remaining engines
        coordinator.close();
        Assertions.assertTrue(factory.find("policy://rec-p?endpoint=ep-open").closed);
        Assertions.assertTrue(factory.find("policy://rec-p?endpoint=ep-active").closed);
    }

    private static CircuitBreakPolicy createPolicy(String name, CircuitBreakLevel level, long version) {
        CircuitBreakPolicy policy = new CircuitBreakPolicy(name);
        policy.supplement(() -> URI.parse("policy://" + name));
        policy.setLevel(level);
        policy.setVersion(version);
        policy.setExceptions(Collections.singleton(IOException.class.getName()));
        policy.setFailureRateThreshold(50F);
        policy.setMinCallsThreshold(2);
        policy.setWaitDurationInOpenState(10);
        policy.setAllowedCallsInHalfOpenState(1);
        return policy;
    }

    /**
     * Deterministic in-memory {@link CircuitBreakerFactory} test adapter.
     */
    private static final class InMemoryCircuitBreakerFactory implements CircuitBreakerFactory {

        private final LongSupplier clock;

        private final List<InMemoryCircuitBreaker> created = new ArrayList<>();

        InMemoryCircuitBreakerFactory(LongSupplier clock) {
            this.clock = clock;
        }

        @Override
        public CircuitBreaker create(CircuitBreakPolicy policy, String name, CircuitBreakerStateListener listener) {
            InMemoryCircuitBreaker breaker = new InMemoryCircuitBreaker(policy, name, clock, listener);
            created.add(breaker);
            if (policy.isForceOpen()) {
                breaker.transition(CircuitBreakerState.OPEN);
            }
            return breaker;
        }

        InMemoryCircuitBreaker find(String name) {
            for (int i = created.size() - 1; i >= 0; i--) {
                if (name.equals(created.get(i).name)) {
                    return created.get(i);
                }
            }
            return null;
        }
    }

    /**
     * Deterministic in-memory {@link CircuitBreaker} test adapter.
     */
    private static final class InMemoryCircuitBreaker implements CircuitBreaker {

        private final CircuitBreakPolicy policy;

        private final String name;

        private final LongSupplier clock;

        private final CircuitBreakerStateListener listener;

        private final AtomicInteger successes = new AtomicInteger();

        private final AtomicInteger errors = new AtomicInteger();

        private final AtomicInteger releases = new AtomicInteger();

        private volatile CircuitBreakerState state = CircuitBreakerState.CLOSED;

        private volatile long openUntil = Long.MIN_VALUE;

        private volatile boolean closed;

        private int windowSuccesses;

        private int windowErrors;

        private int halfOpenRemaining;

        private int halfOpenSuccesses;

        private int halfOpenErrors;

        InMemoryCircuitBreaker(CircuitBreakPolicy policy,
                               String name,
                               LongSupplier clock,
                               CircuitBreakerStateListener listener) {
            this.policy = policy;
            this.name = name;
            this.clock = clock;
            this.listener = listener;
        }

        @Override
        public synchronized boolean tryAcquire() {
            if (state == CircuitBreakerState.DISABLED) {
                return true;
            }
            if (state == CircuitBreakerState.OPEN) {
                if (!policy.isForceOpen() && clock.getAsLong() > openUntil) {
                    transition(CircuitBreakerState.HALF_OPEN);
                    halfOpenRemaining = policy.getAllowedCallsInHalfOpenState();
                    halfOpenSuccesses = 0;
                    halfOpenErrors = 0;
                } else {
                    return false;
                }
            }
            if (state == CircuitBreakerState.HALF_OPEN) {
                if (halfOpenRemaining <= 0) {
                    return false;
                }
                halfOpenRemaining--;
                return true;
            }
            return true;
        }

        @Override
        public synchronized void release() {
            releases.incrementAndGet();
            if (state == CircuitBreakerState.HALF_OPEN) {
                halfOpenRemaining++;
            }
        }

        @Override
        public synchronized void onSuccess(long durationInMs) {
            successes.incrementAndGet();
            if (state == CircuitBreakerState.HALF_OPEN) {
                halfOpenSuccesses++;
                evaluateHalfOpen();
            } else if (state == CircuitBreakerState.CLOSED) {
                windowSuccesses++;
                evaluateClosed();
            }
        }

        @Override
        public synchronized void onError(long durationInMs, Throwable throwable) {
            errors.incrementAndGet();
            if (state == CircuitBreakerState.HALF_OPEN) {
                halfOpenErrors++;
                evaluateHalfOpen();
            } else if (state == CircuitBreakerState.CLOSED) {
                windowErrors++;
                evaluateClosed();
            }
        }

        @Override
        public CircuitBreakerState getState() {
            return state;
        }

        @Override
        public synchronized void close() {
            if (!closed) {
                closed = true;
                transition(CircuitBreakerState.DISABLED);
            }
        }

        private void evaluateClosed() {
            int total = windowSuccesses + windowErrors;
            if (total >= policy.getMinCallsThreshold()) {
                float failureRate = (windowErrors * 100.0F) / total;
                if (failureRate >= policy.getFailureRateThreshold()) {
                    windowSuccesses = 0;
                    windowErrors = 0;
                    openUntil = clock.getAsLong() + policy.getWaitDurationInOpenState() * 1000L;
                    transition(CircuitBreakerState.OPEN);
                }
            }
        }

        private void evaluateHalfOpen() {
            int total = halfOpenSuccesses + halfOpenErrors;
            if (total >= policy.getAllowedCallsInHalfOpenState()) {
                float failureRate = (halfOpenErrors * 100.0F) / total;
                if (failureRate >= policy.getFailureRateThreshold()) {
                    openUntil = clock.getAsLong() + policy.getWaitDurationInOpenState() * 1000L;
                    transition(CircuitBreakerState.OPEN);
                } else {
                    windowSuccesses = 0;
                    windowErrors = 0;
                    transition(CircuitBreakerState.CLOSED);
                }
            }
        }

        private void transition(CircuitBreakerState to) {
            CircuitBreakerState from = this.state;
            if (from != to) {
                this.state = to;
                if (listener != null) {
                    listener.onTransition(from, to);
                }
            }
        }
    }

    /**
     * Minimal {@link ServiceResponse} stub for response-code error matching tests.
     */
    private static final class StubServiceResponse extends AbstractServiceResponse<Object> {

        private final String code;

        StubServiceResponse(String code, Object result, ServiceError error) {
            super(result, error, null);
            this.code = code;
        }

        @Override
        public String getCode() {
            return code;
        }

        @Override
        public Object getResult() {
            return response;
        }

        @Override
        public boolean match(ErrorParserPolicy policy) {
            return true;
        }
    }

}
