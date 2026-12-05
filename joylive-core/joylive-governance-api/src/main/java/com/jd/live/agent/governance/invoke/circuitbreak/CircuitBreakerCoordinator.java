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
import com.jd.live.agent.bootstrap.logger.Logger;
import com.jd.live.agent.bootstrap.logger.LoggerFactory;
import com.jd.live.agent.core.util.URI;
import com.jd.live.agent.governance.exception.CircuitBreakException;
import com.jd.live.agent.governance.exception.ErrorCause;
import com.jd.live.agent.governance.exception.ErrorName;
import com.jd.live.agent.governance.policy.PolicyId;
import com.jd.live.agent.governance.policy.service.circuitbreak.CircuitBreakLevel;
import com.jd.live.agent.governance.policy.service.circuitbreak.CircuitBreakPolicy;
import com.jd.live.agent.governance.policy.service.exception.ErrorParser;
import com.jd.live.agent.governance.response.ServiceResponse;
import com.jd.live.agent.governance.util.Predicates;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.IntUnaryOperator;
import java.util.function.LongSupplier;

/**
 * Unified deep module coordinating multi-level circuit break policies ({@code SERVICE}, {@code API},
 * and {@code INSTANCE}), instance quarantine, protection mode, recovery ramps, atomic multi-breaker
 * permit acquisition/rollback, policy version upgrades, and idle breaker recycling.
 *
 * @since 1.9.2
 */
public class CircuitBreakerCoordinator implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(CircuitBreakerCoordinator.class);

    private static final int RECOVERY_RANDOM_BOUND = 10000;

    private static final CircuitBreakException RESPONSE_ERROR_EXCEPTION =
            new CircuitBreakException("Exception of fuse response code", null, false, false);

    private static final Function<Throwable, ErrorName> DEFAULT_ERROR_FUNCTION =
            t -> new ErrorName(t.getClass().getName(), null);

    private final Function<String, CircuitBreakerFactory> factoryLookup;

    private final Function<String, ErrorParser> errorParserLookup;

    private final LongSupplier clock;

    private final IntUnaryOperator randomInt;

    private final long expireTimeMs;

    private final boolean loggingEnabled;

    private final ConcurrentHashMap<String, AtomicReference<PolicyRuntime>> runtimes = new ConcurrentHashMap<>(128);

    /**
     * Constructs a {@link CircuitBreakerCoordinator} with logging enabled.
     *
     * @param factoryLookup     resolver from policy {@code realizeType} to {@link CircuitBreakerFactory}
     * @param errorParserLookup resolver from parser name to {@link ErrorParser}
     * @param clock             millisecond clock supplier
     * @param randomInt         random integer generator accepting an exclusive upper bound
     * @param expireTimeMs      idle expiration threshold in milliseconds for {@code CLOSED} breakers ({@code <= 0} disables recycling)
     */
    public CircuitBreakerCoordinator(Function<String, CircuitBreakerFactory> factoryLookup,
                                     Function<String, ErrorParser> errorParserLookup,
                                     LongSupplier clock,
                                     IntUnaryOperator randomInt,
                                     long expireTimeMs) {
        this(factoryLookup, errorParserLookup, clock, randomInt, expireTimeMs, true);
    }

    /**
     * Constructs a {@link CircuitBreakerCoordinator}.
     *
     * @param factoryLookup     resolver from policy {@code realizeType} to {@link CircuitBreakerFactory}
     * @param errorParserLookup resolver from parser name to {@link ErrorParser}
     * @param clock             millisecond clock supplier
     * @param randomInt         random integer generator accepting an exclusive upper bound
     * @param expireTimeMs      idle expiration threshold in milliseconds for {@code CLOSED} breakers ({@code <= 0} disables recycling)
     * @param loggingEnabled    whether state transitions are logged
     */
    public CircuitBreakerCoordinator(Function<String, CircuitBreakerFactory> factoryLookup,
                                     Function<String, ErrorParser> errorParserLookup,
                                     LongSupplier clock,
                                     IntUnaryOperator randomInt,
                                     long expireTimeMs,
                                     boolean loggingEnabled) {
        this.factoryLookup = Objects.requireNonNull(factoryLookup, "factoryLookup must not be null");
        this.errorParserLookup = errorParserLookup == null ? name -> null : errorParserLookup;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.randomInt = Objects.requireNonNull(randomInt, "randomInt must not be null");
        this.expireTimeMs = expireTimeMs;
        this.loggingEnabled = loggingEnabled;
    }

    /**
     * Evaluates all applicable circuit break policies for an invocation and opens a per-invocation lease.
     * <p>
     * Captures the candidate count snapshot before excluding any quarantined endpoints, atomically
     * acquires {@code SERVICE}/{@code API} permits (rolling back on rejection), and computes
     * {@code INSTANCE}-level quarantine exclusions and recovery ramp ratios.
     *
     * @param policies             policies configured for this call (may be {@code null} or empty)
     * @param path                 request path (used for {@code API}-level key composition)
     * @param method               request method (used for {@code API}-level key composition)
     * @param candidateEndpointIds candidate endpoint IDs prior to quarantine filtering (may be {@code null} or empty)
     * @return a {@link CircuitBreakSession} carrying admission outcome and invocation lease
     */
    public CircuitBreakSession enter(List<CircuitBreakPolicy> policies,
                                     String path,
                                     String method,
                                     List<String> candidateEndpointIds) {
        if (policies == null || policies.isEmpty()) {
            return PassThroughSession.INSTANCE;
        }
        long now = clock.getAsLong();
        int snapshotCandidates = candidateEndpointIds == null ? 0 : candidateEndpointIds.size();

        List<BreakerSlot> serviceSlots = null;
        List<PolicyRuntime> instanceRuntimes = null;

        for (CircuitBreakPolicy policy : policies) {
            if (policy == null) {
                continue;
            }
            CircuitBreakerFactory factory = factoryLookup.apply(policy.getRealizeType());
            if (factory == null) {
                continue;
            }
            PolicyRuntime runtime = getOrUpdateRuntime(policy, factory);
            CircuitBreakLevel level = policy.getLevel();
            if (level == CircuitBreakLevel.SERVICE) {
                if (serviceSlots == null) {
                    serviceSlots = new ArrayList<>(policies.size());
                }
                String key = runtime.policyKey;
                serviceSlots.add(runtime.getOrCreateSlot(key, null, key, now));
            } else if (level == CircuitBreakLevel.API) {
                if (serviceSlots == null) {
                    serviceSlots = new ArrayList<>(policies.size());
                }
                String apiKey = buildApiKey(policy, runtime.policyKey, path, method);
                serviceSlots.add(runtime.getOrCreateSlot(apiKey, null, apiKey, now));
            } else {
                if (instanceRuntimes == null) {
                    instanceRuntimes = new ArrayList<>(2);
                }
                instanceRuntimes.add(runtime);
            }
        }

        if (serviceSlots == null && instanceRuntimes == null) {
            return PassThroughSession.INSTANCE;
        }

        List<SlotAcquisition> serviceAcquisitions = Collections.emptyList();
        if (serviceSlots != null) {
            CircuitBreakPolicy rejected = checkRecoveryRamp(serviceSlots, now);
            if (rejected != null) {
                return new RejectedSession(rejected);
            }
            serviceAcquisitions = new ArrayList<>(serviceSlots.size());
            for (BreakerSlot slot : serviceSlots) {
                if (!slot.tryAcquire(now)) {
                    rollback(serviceAcquisitions);
                    return new RejectedSession(slot.runtime.policy);
                }
                serviceAcquisitions.add(new SlotAcquisition(slot, true));
            }
        }

        Set<String> excludedEndpoints = Collections.emptySet();
        Map<String, Double> recoveryRatios = Collections.emptyMap();
        if (instanceRuntimes != null && snapshotCandidates > 0 && hasAnyInstanceActivity(instanceRuntimes)) {
            excludedEndpoints = null;
            recoveryRatios = null;
            for (int i = 0; i < snapshotCandidates; i++) {
                String endpointId = candidateEndpointIds.get(i);
                if (endpointId == null) {
                    continue;
                }
                boolean excluded = false;
                Double minRatio = null;
                for (PolicyRuntime runtime : instanceRuntimes) {
                    BreakerSlot slot = runtime.getSlot(endpointId);
                    if (slot == null) {
                        continue;
                    }
                    if (slot.isOpen(now)) {
                        if (!runtime.isProtected(now, snapshotCandidates)) {
                            excluded = true;
                            break;
                        }
                    } else {
                        Double ratio = slot.getRecoveryRatio(now);
                        if (ratio != null && (minRatio == null || ratio < minRatio)) {
                            minRatio = ratio;
                        }
                    }
                }
                if (excluded) {
                    if (excludedEndpoints == null) {
                        excludedEndpoints = new HashSet<>(4);
                    }
                    excludedEndpoints.add(endpointId);
                } else if (minRatio != null) {
                    if (recoveryRatios == null) {
                        recoveryRatios = new HashMap<>(4);
                    }
                    recoveryRatios.put(endpointId, minRatio);
                }
            }
            if (excludedEndpoints == null) {
                excludedEndpoints = Collections.emptySet();
            }
            if (recoveryRatios == null) {
                recoveryRatios = Collections.emptyMap();
            }
        }

        return new ActiveSession(
                this,
                snapshotCandidates,
                serviceAcquisitions,
                instanceRuntimes == null ? Collections.emptyList() : instanceRuntimes,
                excludedEndpoints,
                recoveryRatios);
    }

    /**
     * Recycles idle {@code CLOSED} circuit breakers that have exceeded {@code expireTimeMs}
     * and are not in an active recovery ramp.
     *
     * @return the number of circuit breakers recycled
     */
    public int recycle() {
        if (expireTimeMs <= 0L) {
            return 0;
        }
        long now = clock.getAsLong();
        int recycled = 0;
        for (Map.Entry<String, AtomicReference<PolicyRuntime>> entry : runtimes.entrySet()) {
            PolicyRuntime runtime = entry.getValue().get();
            if (runtime == null) {
                continue;
            }
            recycled += runtime.recycle(now, expireTimeMs);
            if (runtime.isEmpty()) {
                runtimes.computeIfPresent(entry.getKey(), (k, ref) -> {
                    PolicyRuntime current = ref.get();
                    return current == runtime && current.isEmpty() ? null : ref;
                });
            }
        }
        return recycled;
    }

    /**
     * Closes all managed circuit breaker engines and clears all quarantine and recovery state.
     */
    @Override
    public void close() {
        for (Iterator<Map.Entry<String, AtomicReference<PolicyRuntime>>> it = runtimes.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, AtomicReference<PolicyRuntime>> entry = it.next();
            PolicyRuntime runtime = entry.getValue().getAndSet(null);
            if (runtime != null) {
                runtime.close();
            }
            it.remove();
        }
    }

    private PolicyRuntime getOrUpdateRuntime(CircuitBreakPolicy policy, CircuitBreakerFactory factory) {
        String policyKey = resolvePolicyKey(policy);
        AtomicReference<PolicyRuntime> ref = runtimes.computeIfAbsent(policyKey, k -> new AtomicReference<>());
        while (true) {
            PolicyRuntime current = ref.get();
            if (current != null && !current.isClosed() && policy.getVersion() <= current.version) {
                return current;
            }
            PolicyRuntime created = new PolicyRuntime(this, policyKey, policy, factory);
            if (ref.compareAndSet(current, created)) {
                if (current != null) {
                    current.close();
                }
                return created;
            }
        }
    }

    private boolean hasAnyInstanceActivity(List<PolicyRuntime> instanceRuntimes) {
        for (PolicyRuntime runtime : instanceRuntimes) {
            if (!runtime.quarantined.isEmpty() || !runtime.recovering.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private CircuitBreakPolicy checkRecoveryRamp(List<BreakerSlot> slots, long now) {
        BreakerSlot minSlot = null;
        Double minRatio = null;
        for (BreakerSlot slot : slots) {
            Double ratio = slot.getRecoveryRatio(now);
            if (ratio != null && (minRatio == null || ratio < minRatio)) {
                minRatio = ratio;
                minSlot = slot;
            }
        }
        if (minSlot != null) {
            int threshold = (int) (minRatio * RECOVERY_RANDOM_BOUND);
            if (randomInt.applyAsInt(RECOVERY_RANDOM_BOUND) >= threshold) {
                return minSlot.runtime.policy;
            }
        }
        return null;
    }

    private void recordResponse(List<SlotAcquisition> acquisitions,
                                int snapshotCandidates,
                                long durationMs,
                                ServiceResponse response,
                                Function<Throwable, ErrorName> errorFunction) {
        long now = clock.getAsLong();
        Function<Throwable, ErrorName> nameFunc = errorFunction != null ? errorFunction : DEFAULT_ERROR_FUNCTION;
        for (SlotAcquisition acq : acquisitions) {
            if (!acq.permitAcquired) {
                continue;
            }
            BreakerSlot slot = acq.slot;
            if (response != null && Predicates.isError(slot.runtime.policy, nameFunc, response, null, errorParserLookup)) {
                recordSlotError(slot, snapshotCandidates, durationMs, RESPONSE_ERROR_EXCEPTION, now);
            } else {
                slot.onSuccess(durationMs);
            }
        }
    }

    private void recordThrowable(List<SlotAcquisition> acquisitions,
                                 int snapshotCandidates,
                                 long durationMs,
                                 Throwable throwable,
                                 Function<Throwable, ErrorName> errorFunction) {
        if (throwable instanceof RejectCircuitBreakException) {
            rollback(acquisitions);
            return;
        }
        long now = clock.getAsLong();
        Function<Throwable, ErrorName> nameFunc = errorFunction != null ? errorFunction : DEFAULT_ERROR_FUNCTION;
        ErrorCause cause = ErrorCause.cause(throwable, nameFunc, null);
        for (SlotAcquisition acq : acquisitions) {
            if (!acq.permitAcquired) {
                continue;
            }
            BreakerSlot slot = acq.slot;
            if (cause != null && cause.match(slot.runtime.policy)) {
                recordSlotError(slot, snapshotCandidates, durationMs, cause.getCause(), now);
            } else {
                slot.onSuccess(durationMs);
            }
        }
    }

    private void recordSlotError(BreakerSlot slot,
                                 int snapshotCandidates,
                                 long durationMs,
                                 Throwable error,
                                 long now) {
        if (slot.runtime.shouldSuppressNewError(slot, now, snapshotCandidates)) {
            slot.release();
        } else {
            slot.onError(durationMs, error);
        }
    }

    private static void rollback(List<SlotAcquisition> acquisitions) {
        if (acquisitions == null || acquisitions.isEmpty()) {
            return;
        }
        for (int i = acquisitions.size() - 1; i >= 0; i--) {
            SlotAcquisition acq = acquisitions.get(i);
            if (acq.permitAcquired) {
                acq.slot.release();
            }
        }
    }

    private static String resolvePolicyKey(CircuitBreakPolicy policy) {
        URI uri = policy.getUri();
        if (uri != null) {
            return uri.toString();
        }
        String name = policy.getName();
        return name != null && !name.isEmpty() ? "policy://" + name : "policy://" + System.identityHashCode(policy);
    }

    private static String buildApiKey(CircuitBreakPolicy policy, String policyKey, String path, String method) {
        URI uri = policy.getUri();
        if (uri != null) {
            return uri.path(path).parameter(PolicyId.KEY_SERVICE_METHOD, method).toString();
        }
        StringBuilder sb = new StringBuilder(policyKey);
        if (path != null) {
            sb.append(path);
        }
        if (method != null) {
            sb.append('?').append(PolicyId.KEY_SERVICE_METHOD).append('=').append(method);
        }
        return sb.toString();
    }

    private static String buildInstanceResourceName(CircuitBreakPolicy policy, String policyKey, String endpointId) {
        URI uri = policy.getUri();
        if (uri != null) {
            return uri.parameter(PolicyId.KEY_SERVICE_ENDPOINT, endpointId).toString();
        }
        return policyKey + "?" + PolicyId.KEY_SERVICE_ENDPOINT + "=" + endpointId;
    }

    private static int maxQuarantined(CircuitBreakPolicy policy, int instances) {
        if (instances <= 0) {
            return 0;
        }
        return (int) Math.floor(instances * (double) policy.getOutlierMaxPercent() / 100.0d);
    }

    /**
     * Per-policy runtime container isolating slots, quarantined ({@code OPEN}) endpoints,
     * and recovering ({@code RECOVER}) endpoints for a single policy version.
     */
    private static final class PolicyRuntime {

        private final CircuitBreakerCoordinator coordinator;

        private final String policyKey;

        private final CircuitBreakPolicy policy;

        private final long version;

        private final CircuitBreakerFactory factory;

        private final boolean protectionSupported;

        private final AtomicBoolean closed = new AtomicBoolean(false);

        private final ConcurrentHashMap<String, BreakerSlot> slots = new ConcurrentHashMap<>(16);

        private final ConcurrentHashMap<String, BreakerSlot> quarantined = new ConcurrentHashMap<>(16);

        private final ConcurrentHashMap<String, BreakerSlot> recovering = new ConcurrentHashMap<>(16);

        PolicyRuntime(CircuitBreakerCoordinator coordinator,
                      String policyKey,
                      CircuitBreakPolicy policy,
                      CircuitBreakerFactory factory) {
            this.coordinator = coordinator;
            this.policyKey = policyKey;
            this.policy = policy;
            this.version = policy.getVersion();
            this.factory = factory;
            this.protectionSupported = policy.getLevel().isProtectionSupported();
        }

        boolean isClosed() {
            return closed.get();
        }

        boolean isEmpty() {
            return slots.isEmpty();
        }

        BreakerSlot getSlot(String slotKey) {
            return slots.get(slotKey);
        }

        BreakerSlot getOrCreateSlot(String slotKey, String endpointId, String resourceName, long now) {
            BreakerSlot existing = slots.get(slotKey);
            if (existing != null && !existing.isClosed()) {
                return existing;
            }
            BreakerSlot created = new BreakerSlot(this, slotKey, endpointId, resourceName, now);
            CircuitBreaker engine = factory.create(policy, resourceName, created::onTransition);
            created.attach(engine);
            BreakerSlot previous = slots.putIfAbsent(slotKey, created);
            if (previous != null && !previous.isClosed()) {
                created.close();
                return previous;
            }
            if (previous != null) {
                if (!slots.replace(slotKey, previous, created)) {
                    created.close();
                    BreakerSlot winner = slots.get(slotKey);
                    return winner != null ? winner : created;
                }
            }
            if (closed.get()) {
                slots.remove(slotKey, created);
                created.close();
            }
            return created;
        }

        int activeQuarantinedCount(long now) {
            if (quarantined.isEmpty()) {
                return 0;
            }
            int count = 0;
            for (Map.Entry<String, BreakerSlot> entry : quarantined.entrySet()) {
                BreakerSlot slot = entry.getValue();
                if (slot.isOpen(now)) {
                    count++;
                } else {
                    quarantined.remove(entry.getKey(), slot);
                }
            }
            return count;
        }

        boolean isProtected(long now, int snapshotCandidates) {
            if (!protectionSupported) {
                return false;
            }
            return activeQuarantinedCount(now) > maxQuarantined(policy, snapshotCandidates);
        }

        boolean shouldSuppressNewError(BreakerSlot slot, long now, int snapshotCandidates) {
            if (!protectionSupported) {
                return false;
            }
            // Endpoints already OPEN or HALF_OPEN must keep recording their own probe errors.
            if (slot.isOpenOrHalfOpen(now)) {
                return false;
            }
            return activeQuarantinedCount(now) + 1 > maxQuarantined(policy, snapshotCandidates);
        }

        void markQuarantined(String endpointId, BreakerSlot slot) {
            if (endpointId != null && !closed.get() && !slot.isClosed()) {
                quarantined.put(endpointId, slot);
                recovering.remove(endpointId, slot);
            }
        }

        void removeQuarantined(String endpointId, BreakerSlot slot) {
            if (endpointId != null) {
                quarantined.remove(endpointId, slot);
            }
        }

        void markRecovering(String endpointId, BreakerSlot slot) {
            if (endpointId != null && !closed.get() && !slot.isClosed()) {
                recovering.put(endpointId, slot);
            }
        }

        void removeRecovering(String endpointId, BreakerSlot slot) {
            if (endpointId != null) {
                recovering.remove(endpointId, slot);
            }
        }

        int recycle(long now, long expireTimeMs) {
            int recycled = 0;
            for (Map.Entry<String, BreakerSlot> entry : slots.entrySet()) {
                BreakerSlot slot = entry.getValue();
                if (slot.isExpired(now, expireTimeMs)) {
                    boolean[] removed = new boolean[1];
                    slots.computeIfPresent(entry.getKey(), (k, current) -> {
                        if (current == slot && current.isExpired(now, expireTimeMs)) {
                            removed[0] = true;
                            return null;
                        }
                        return current;
                    });
                    if (removed[0]) {
                        slot.close();
                        recycled++;
                    }
                }
            }
            return recycled;
        }

        void close() {
            if (closed.compareAndSet(false, true)) {
                for (BreakerSlot slot : slots.values()) {
                    slot.close();
                }
                slots.clear();
                quarantined.clear();
                recovering.clear();
            }
        }
    }

    /**
     * Managed engine slot tracking state windows, last access timestamp, and quarantine/recovery registration.
     */
    private static final class BreakerSlot {

        private final PolicyRuntime runtime;

        private final String slotKey;

        private final String endpointId;

        private final String resourceName;

        private final AtomicBoolean closed = new AtomicBoolean(false);

        private final AtomicReference<StateWindow> windowRef = new AtomicReference<>();

        private volatile CircuitBreaker engine;

        private volatile long lastAccessTime;

        BreakerSlot(PolicyRuntime runtime, String slotKey, String endpointId, String resourceName, long now) {
            this.runtime = runtime;
            this.slotKey = slotKey;
            this.endpointId = endpointId;
            this.resourceName = resourceName;
            this.lastAccessTime = now;
        }

        void attach(CircuitBreaker engine) {
            this.engine = engine;
        }

        boolean isClosed() {
            return closed.get();
        }

        boolean tryAcquire(long now) {
            if (closed.get()) {
                return true;
            }
            this.lastAccessTime = now;
            CircuitBreaker current = this.engine;
            return current == null || current.tryAcquire();
        }

        void release() {
            if (!closed.get()) {
                CircuitBreaker current = this.engine;
                if (current != null) {
                    current.release();
                }
            }
        }

        void onSuccess(long durationMs) {
            if (!closed.get()) {
                CircuitBreaker current = this.engine;
                if (current != null) {
                    current.onSuccess(durationMs);
                }
            }
        }

        void onError(long durationMs, Throwable error) {
            if (!closed.get()) {
                CircuitBreaker current = this.engine;
                if (current != null) {
                    current.onError(durationMs, error);
                }
            }
        }

        void onTransition(CircuitBreakerState from, CircuitBreakerState to) {
            if (closed.get() || runtime.isClosed()) {
                return;
            }
            if (runtime.coordinator.loggingEnabled && logger.isInfoEnabled()) {
                logger.info("CircuitBreak state is transitioned from {} to {}, uri={}", from, to, resourceName);
            }
            long now = runtime.coordinator.clock.getAsLong();
            switch (to) {
                case OPEN:
                    long openEnd = runtime.policy.isForceOpen()
                            ? Long.MAX_VALUE
                            : now + runtime.policy.getWaitDurationInOpenState() * 1000L;
                    windowRef.set(new StateWindow(CircuitBreakerState.OPEN, now, openEnd));
                    runtime.markQuarantined(endpointId, this);
                    break;
                case HALF_OPEN:
                    windowRef.set(new StateWindow(CircuitBreakerState.HALF_OPEN, now, Long.MAX_VALUE));
                    runtime.removeQuarantined(endpointId, this);
                    runtime.removeRecovering(endpointId, this);
                    break;
                case CLOSED:
                    runtime.removeQuarantined(endpointId, this);
                    if (runtime.policy.isRecoveryEnabled()
                            && (from == CircuitBreakerState.OPEN || from == CircuitBreakerState.HALF_OPEN)) {
                        windowRef.set(new StateWindow(CircuitBreakerState.CLOSED, now, now + runtime.policy.getRecoveryDuration()));
                        runtime.markRecovering(endpointId, this);
                    } else {
                        windowRef.set(null);
                        runtime.removeRecovering(endpointId, this);
                    }
                    break;
                case DISABLED:
                default:
                    windowRef.set(null);
                    runtime.removeQuarantined(endpointId, this);
                    runtime.removeRecovering(endpointId, this);
                    break;
            }
        }

        boolean isOpen(long now) {
            StateWindow window = windowRef.get();
            return window != null && window.state == CircuitBreakerState.OPEN && now <= window.endTime;
        }

        boolean isOpenOrHalfOpen(long now) {
            StateWindow window = windowRef.get();
            if (window != null
                    && (window.state == CircuitBreakerState.OPEN || window.state == CircuitBreakerState.HALF_OPEN)) {
                return true;
            }
            CircuitBreaker current = this.engine;
            if (current != null) {
                CircuitBreakerState state = current.getState();
                return state == CircuitBreakerState.OPEN || state == CircuitBreakerState.HALF_OPEN;
            }
            return false;
        }

        Double getRecoveryRatio(long now) {
            StateWindow window = windowRef.get();
            if (window == null || window.state != CircuitBreakerState.CLOSED) {
                return null;
            }
            if (now >= window.endTime) {
                windowRef.compareAndSet(window, null);
                runtime.removeRecovering(endpointId, this);
                return null;
            }
            return runtime.policy.getRecoveryRatio(now - window.startTime);
        }

        boolean isExpired(long now, long expireTimeMs) {
            if (now - lastAccessTime < expireTimeMs) {
                return false;
            }
            if (getRecoveryRatio(now) != null) {
                return false;
            }
            CircuitBreaker current = this.engine;
            return current == null || current.getState() == CircuitBreakerState.CLOSED;
        }

        void close() {
            if (closed.compareAndSet(false, true)) {
                windowRef.set(null);
                runtime.removeQuarantined(endpointId, this);
                runtime.removeRecovering(endpointId, this);
                CircuitBreaker current = this.engine;
                if (current != null) {
                    current.close();
                }
            }
        }
    }

    /**
     * Immutable state transition time window.
     */
    private static final class StateWindow {

        private final CircuitBreakerState state;

        private final long startTime;

        private final long endTime;

        StateWindow(CircuitBreakerState state, long startTime, long endTime) {
            this.state = state;
            this.startTime = startTime;
            this.endTime = endTime;
        }
    }

    /**
     * Records a single slot acquisition and whether an underlying engine permit was actually acquired.
     */
    private static final class SlotAcquisition {

        private final BreakerSlot slot;

        private final boolean permitAcquired;

        SlotAcquisition(BreakerSlot slot, boolean permitAcquired) {
            this.slot = slot;
            this.permitAcquired = permitAcquired;
        }
    }

    /**
     * Singleton pass-through session used when no circuit break policies apply.
     */
    private static final class PassThroughSession implements CircuitBreakSession {

        static final PassThroughSession INSTANCE = new PassThroughSession();

        @Override
        public boolean isAllowed() {
            return true;
        }

        @Override
        public CircuitBreakPolicy getRejectedPolicy() {
            return null;
        }

        @Override
        public boolean hasEndpointAdjustments() {
            return false;
        }

        @Override
        public boolean isEndpointAllowed(String endpointId) {
            return true;
        }

        @Override
        public Double getRecoveryRatio(String endpointId) {
            return null;
        }

        @Override
        public boolean elect(String endpointId) {
            return true;
        }

        @Override
        public void onSuccess(long durationMs, ServiceResponse response, Function<Throwable, ErrorName> errorFunction) {
            // no-op
        }

        @Override
        public void onFailure(long durationMs, Throwable throwable, Function<Throwable, ErrorName> errorFunction) {
            // no-op
        }

        @Override
        public void cancel() {
            // no-op
        }
    }

    /**
     * Session representing a rejected {@code SERVICE} or {@code API} admission.
     */
    private static final class RejectedSession implements CircuitBreakSession {

        private final CircuitBreakPolicy rejectedPolicy;

        RejectedSession(CircuitBreakPolicy rejectedPolicy) {
            this.rejectedPolicy = rejectedPolicy;
        }

        @Override
        public boolean isAllowed() {
            return false;
        }

        @Override
        public CircuitBreakPolicy getRejectedPolicy() {
            return rejectedPolicy;
        }

        @Override
        public boolean hasEndpointAdjustments() {
            return false;
        }

        @Override
        public boolean isEndpointAllowed(String endpointId) {
            return false;
        }

        @Override
        public Double getRecoveryRatio(String endpointId) {
            return null;
        }

        @Override
        public boolean elect(String endpointId) {
            return false;
        }

        @Override
        public void onSuccess(long durationMs, ServiceResponse response, Function<Throwable, ErrorName> errorFunction) {
            // no-op
        }

        @Override
        public void onFailure(long durationMs, Throwable throwable, Function<Throwable, ErrorName> errorFunction) {
            // no-op
        }

        @Override
        public void cancel() {
            // no-op
        }
    }

    /**
     * Active invocation lease coordinating election retries and idempotent completion.
     */
    private static final class ActiveSession implements CircuitBreakSession {

        private final CircuitBreakerCoordinator coordinator;

        private final int snapshotCandidates;

        private final List<SlotAcquisition> serviceAcquisitions;

        private final List<PolicyRuntime> instanceRuntimes;

        private final Set<String> excludedEndpoints;

        private final Map<String, Double> recoveryRatios;

        private final AtomicBoolean settled = new AtomicBoolean(false);

        private volatile List<SlotAcquisition> instanceAcquisitions = Collections.emptyList();

        ActiveSession(CircuitBreakerCoordinator coordinator,
                      int snapshotCandidates,
                      List<SlotAcquisition> serviceAcquisitions,
                      List<PolicyRuntime> instanceRuntimes,
                      Set<String> excludedEndpoints,
                      Map<String, Double> recoveryRatios) {
            this.coordinator = coordinator;
            this.snapshotCandidates = snapshotCandidates;
            this.serviceAcquisitions = serviceAcquisitions;
            this.instanceRuntimes = instanceRuntimes;
            this.excludedEndpoints = excludedEndpoints;
            this.recoveryRatios = recoveryRatios;
        }

        @Override
        public boolean isAllowed() {
            return true;
        }

        @Override
        public CircuitBreakPolicy getRejectedPolicy() {
            return null;
        }

        @Override
        public boolean hasEndpointAdjustments() {
            return !excludedEndpoints.isEmpty() || !recoveryRatios.isEmpty();
        }

        @Override
        public boolean isEndpointAllowed(String endpointId) {
            return endpointId == null || !excludedEndpoints.contains(endpointId);
        }

        @Override
        public Double getRecoveryRatio(String endpointId) {
            return endpointId == null ? null : recoveryRatios.get(endpointId);
        }

        @Override
        public boolean elect(String endpointId) {
            if (endpointId == null || instanceRuntimes.isEmpty()) {
                return true;
            }
            if (settled.get()) {
                return false;
            }
            // If re-electing within the same session, release prior instance permits first.
            if (!instanceAcquisitions.isEmpty()) {
                rollback(instanceAcquisitions);
                instanceAcquisitions = Collections.emptyList();
            }
            long now = coordinator.clock.getAsLong();
            List<BreakerSlot> slots = new ArrayList<>(instanceRuntimes.size());
            for (PolicyRuntime runtime : instanceRuntimes) {
                String resourceName = buildInstanceResourceName(runtime.policy, runtime.policyKey, endpointId);
                slots.add(runtime.getOrCreateSlot(endpointId, endpointId, resourceName, now));
            }
            if (coordinator.checkRecoveryRamp(slots, now) != null) {
                return false;
            }
            List<SlotAcquisition> acquired = new ArrayList<>(slots.size());
            for (BreakerSlot slot : slots) {
                if (slot.tryAcquire(now)) {
                    acquired.add(new SlotAcquisition(slot, true));
                } else if (!slot.runtime.policy.isForceOpen() && slot.runtime.isProtected(now, snapshotCandidates)) {
                    acquired.add(new SlotAcquisition(slot, false));
                } else {
                    rollback(acquired);
                    return false;
                }
            }
            this.instanceAcquisitions = acquired;
            return true;
        }

        @Override
        public void onSuccess(long durationMs, ServiceResponse response, Function<Throwable, ErrorName> errorFunction) {
            if (!settled.compareAndSet(false, true)) {
                return;
            }
            coordinator.recordResponse(serviceAcquisitions, snapshotCandidates, durationMs, response, errorFunction);
            coordinator.recordResponse(instanceAcquisitions, snapshotCandidates, durationMs, response, errorFunction);
        }

        @Override
        public void onFailure(long durationMs, Throwable throwable, Function<Throwable, ErrorName> errorFunction) {
            if (!settled.compareAndSet(false, true)) {
                return;
            }
            coordinator.recordThrowable(serviceAcquisitions, snapshotCandidates, durationMs, throwable, errorFunction);
            coordinator.recordThrowable(instanceAcquisitions, snapshotCandidates, durationMs, throwable, errorFunction);
        }

        @Override
        public void cancel() {
            if (!settled.compareAndSet(false, true)) {
                return;
            }
            rollback(instanceAcquisitions);
            rollback(serviceAcquisitions);
        }
    }

}
