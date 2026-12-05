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

/**
 * Narrow sliding-window state machine contract for a single circuit breaker resource.
 * <p>
 * Higher-level governance concerns (quarantine tracking, protection mode, recovery ramps,
 * multi-breaker rollback, pooling, and recycling) live in {@link CircuitBreakerCoordinator}.
 *
 * @since 1.1.0
 */
public interface CircuitBreaker extends AutoCloseable {

    /**
     * Attempts to acquire permission for a single call.
     *
     * @return {@code true} if permission was granted, {@code false} otherwise
     */
    boolean tryAcquire();

    /**
     * Releases a previously acquired permission without recording an outcome.
     */
    void release();

    /**
     * Records a successful call duration.
     *
     * @param durationInMs elapsed call duration in milliseconds
     */
    void onSuccess(long durationInMs);

    /**
     * Records a failed call duration and cause.
     *
     * @param durationInMs elapsed call duration in milliseconds
     * @param throwable    the error that caused the failure
     */
    void onError(long durationInMs, Throwable throwable);

    /**
     * Returns the current state of the underlying state machine.
     *
     * @return the current {@link CircuitBreakerState}
     */
    CircuitBreakerState getState();

    /**
     * Closes the engine and releases any internal resources (such as auto-half-open timers).
     */
    @Override
    default void close() {
        // no-op by default
    }

}
