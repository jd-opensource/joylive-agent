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

import com.jd.live.agent.governance.exception.ErrorName;
import com.jd.live.agent.governance.policy.service.circuitbreak.CircuitBreakPolicy;
import com.jd.live.agent.governance.response.ServiceResponse;

import java.util.function.Function;

/**
 * Per-invocation lease returned by {@link CircuitBreakerCoordinator#enter}.
 * <p>
 * Carries the frozen candidate-count snapshot, acquired permits, and idempotent outcome recording
 * across candidate filtering, load-balancer election retries, and call completion.
 *
 * @since 1.9.2
 */
public interface CircuitBreakSession {

    /**
     * Indicates whether {@code SERVICE} and {@code API} level policies admitted this invocation.
     *
     * @return {@code true} if admitted, {@code false} if rejected or degraded
     */
    boolean isAllowed();

    /**
     * Returns the policy that blocked this invocation when {@link #isAllowed()} is {@code false}.
     *
     * @return the rejecting {@link CircuitBreakPolicy}, or {@code null} when admitted
     */
    CircuitBreakPolicy getRejectedPolicy();

    /**
     * Fast-path check indicating whether any candidate endpoint is quarantined or in a recovery ramp.
     * When {@code false}, callers can skip scanning and filtering candidate endpoints entirely.
     *
     * @return {@code true} if candidate filtering or recovery weight adjustment is needed
     */
    boolean hasEndpointAdjustments();

    /**
     * Checks whether the specified candidate endpoint survives quarantine filtering.
     *
     * @param endpointId the endpoint identifier
     * @return {@code true} if the endpoint is eligible for election
     */
    boolean isEndpointAllowed(String endpointId);

    /**
     * Returns the effective recovery ramp weight ratio for the specified endpoint, if any.
     *
     * @param endpointId the endpoint identifier
     * @return minimum recovery ratio in {@code (0, 1]}, or {@code null} if not in recovery ramp
     */
    Double getRecoveryRatio(String endpointId);

    /**
     * Attempts to acquire permits for all {@code INSTANCE}-level policies targeting the elected endpoint.
     * May be called repeatedly during load-balancer election retries; a failed attempt rolls back only
     * its own {@code INSTANCE} permits while preserving admitted {@code SERVICE}/{@code API} permits.
     *
     * @param endpointId the elected endpoint identifier
     * @return {@code true} if permits were acquired (or bypassed under protection mode)
     */
    boolean elect(String endpointId);

    /**
     * Records a successful call with no response-body error inspection.
     *
     * @param durationMs elapsed call duration in milliseconds
     */
    default void onSuccess(long durationMs) {
        onSuccess(durationMs, null, null);
    }

    /**
     * Records a completed call response across all acquired circuit breakers (idempotent).
     *
     * @param durationMs    elapsed call duration in milliseconds
     * @param response      optional service response checked against error codes/messages
     * @param errorFunction optional extractor mapping response throwables to {@link ErrorName}
     */
    void onSuccess(long durationMs, ServiceResponse response, Function<Throwable, ErrorName> errorFunction);

    /**
     * Records a failed call using default exception matching (idempotent).
     *
     * @param durationMs elapsed call duration in milliseconds
     * @param throwable  the failure throwable
     */
    default void onFailure(long durationMs, Throwable throwable) {
        onFailure(durationMs, throwable, null);
    }

    /**
     * Records a failed call across all acquired circuit breakers (idempotent).
     * {@code RejectCircuitBreakException} releases acquired permits without counting as an error.
     *
     * @param durationMs    elapsed call duration in milliseconds
     * @param throwable     the failure throwable
     * @param errorFunction optional extractor mapping throwables to {@link ErrorName}
     */
    void onFailure(long durationMs, Throwable throwable, Function<Throwable, ErrorName> errorFunction);

    /**
     * Cancels an unsettled invocation and releases all acquired permits without recording outcomes (idempotent).
     */
    void cancel();

}
