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

import com.jd.live.agent.governance.invoke.circuitbreak.CircuitBreaker;
import com.jd.live.agent.governance.invoke.circuitbreak.CircuitBreakerState;
import com.jd.live.agent.governance.invoke.circuitbreak.CircuitBreakerStateListener;
import io.github.resilience4j.circuitbreaker.CircuitBreaker.State;
import io.github.resilience4j.circuitbreaker.CircuitBreaker.StateTransition;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Thin Resilience4j adapter implementing the narrow {@link CircuitBreaker} sliding-window contract.
 *
 * @since 1.1.0
 */
public class Resilience4jCircuitBreaker implements CircuitBreaker {

    private final io.github.resilience4j.circuitbreaker.CircuitBreaker delegate;

    private final AtomicBoolean active = new AtomicBoolean(true);

    public Resilience4jCircuitBreaker(io.github.resilience4j.circuitbreaker.CircuitBreaker delegate,
                                      CircuitBreakerStateListener listener) {
        this.delegate = delegate;
        if (listener != null) {
            this.delegate.getEventPublisher().onStateTransition(event -> {
                if (active.get()) {
                    StateTransition transition = event.getStateTransition();
                    listener.onTransition(mapState(transition.getFromState()), mapState(transition.getToState()));
                }
            });
        }
    }

    @Override
    public boolean tryAcquire() {
        return delegate.tryAcquirePermission();
    }

    @Override
    public void release() {
        delegate.releasePermission();
    }

    @Override
    public void onSuccess(long durationInMs) {
        delegate.onSuccess(durationInMs, TimeUnit.MILLISECONDS);
    }

    @Override
    public void onError(long durationInMs, Throwable throwable) {
        delegate.onError(durationInMs, TimeUnit.MILLISECONDS, throwable);
    }

    @Override
    public CircuitBreakerState getState() {
        return mapState(delegate.getState());
    }

    @Override
    public void close() {
        if (active.compareAndSet(true, false)) {
            delegate.transitionToDisabledState();
        }
    }

    private static CircuitBreakerState mapState(State state) {
        switch (state) {
            case OPEN:
            case FORCED_OPEN:
                return CircuitBreakerState.OPEN;
            case HALF_OPEN:
                return CircuitBreakerState.HALF_OPEN;
            case DISABLED:
                return CircuitBreakerState.DISABLED;
            case CLOSED:
            case METRICS_ONLY:
            default:
                return CircuitBreakerState.CLOSED;
        }
    }

}
