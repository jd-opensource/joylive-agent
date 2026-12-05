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

import com.jd.live.agent.core.extension.annotation.Extension;
import com.jd.live.agent.core.inject.annotation.Inject;
import com.jd.live.agent.core.inject.annotation.Injectable;
import com.jd.live.agent.governance.config.GovernanceConfig;
import com.jd.live.agent.governance.config.ServiceConfig;
import com.jd.live.agent.governance.invoke.circuitbreak.CircuitBreaker;
import com.jd.live.agent.governance.invoke.circuitbreak.CircuitBreakerFactory;
import com.jd.live.agent.governance.invoke.circuitbreak.CircuitBreakerStateListener;
import com.jd.live.agent.governance.policy.service.circuitbreak.CircuitBreakPolicy;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.SlidingWindowType;
import io.github.resilience4j.circuitbreaker.internal.CircuitBreakerStateMachine;

import java.time.Clock;
import java.time.Duration;

import static com.jd.live.agent.governance.policy.service.circuitbreak.CircuitBreakPolicy.SLIDING_WINDOW_COUNT;

/**
 * Stateless Resilience4j implementation of {@link CircuitBreakerFactory}.
 * Creates independent circuit breaker instances without a shared static registry.
 *
 * @since 1.1.0
 */
@Injectable
@Extension(value = "Resilience4j")
public class Resilience4jCircuitBreakerFactory implements CircuitBreakerFactory {

    @Inject(GovernanceConfig.COMPONENT_GOVERNANCE_CONFIG)
    private GovernanceConfig governanceConfig;

    private final Clock clock;

    private final Boolean autoHalfOpenOverride;

    public Resilience4jCircuitBreakerFactory() {
        this(null, null);
    }

    public Resilience4jCircuitBreakerFactory(Clock clock, Boolean autoHalfOpenOverride) {
        this.clock = clock;
        this.autoHalfOpenOverride = autoHalfOpenOverride;
    }

    @Override
    public CircuitBreaker create(CircuitBreakPolicy policy, String name, CircuitBreakerStateListener listener) {
        CircuitBreakerConfig config = buildConfig(policy);
        io.github.resilience4j.circuitbreaker.CircuitBreaker delegate = clock == null
                ? io.github.resilience4j.circuitbreaker.CircuitBreaker.of(name, config)
                : new CircuitBreakerStateMachine(name, config, clock);
        Resilience4jCircuitBreaker adapter = new Resilience4jCircuitBreaker(delegate, listener);
        if (policy.isForceOpen()) {
            delegate.transitionToForcedOpenState();
        }
        return adapter;
    }

    private CircuitBreakerConfig buildConfig(CircuitBreakPolicy policy) {
        CircuitBreakerConfig.Builder builder = CircuitBreakerConfig.custom()
                .slidingWindowType(SLIDING_WINDOW_COUNT.equals(policy.getSlidingWindowType())
                        ? SlidingWindowType.COUNT_BASED
                        : SlidingWindowType.TIME_BASED)
                .slidingWindowSize(policy.getSlidingWindowSize())
                .minimumNumberOfCalls(policy.getMinCallsThreshold())
                .failureRateThreshold(policy.getFailureRateThreshold())
                .slowCallRateThreshold(policy.getSlowCallRateThreshold())
                .slowCallDurationThreshold(Duration.ofMillis(policy.getSlowCallDurationThreshold()))
                .waitDurationInOpenState(Duration.ofSeconds(policy.getWaitDurationInOpenState()))
                .permittedNumberOfCallsInHalfOpenState(policy.getAllowedCallsInHalfOpenState())
                .recordException(e -> true);
        if (policy.getMaxWaitDurationInHalfOpenState() > 0) {
            builder.maxWaitDurationInHalfOpenState(Duration.ofMillis(policy.getMaxWaitDurationInHalfOpenState()));
        }
        if (isAutoHalfOpenEnabled()) {
            builder.automaticTransitionFromOpenToHalfOpenEnabled(true);
        }
        return builder.build();
    }

    private boolean isAutoHalfOpenEnabled() {
        if (autoHalfOpenOverride != null) {
            return autoHalfOpenOverride;
        }
        ServiceConfig serviceConfig = governanceConfig == null ? null : governanceConfig.getServiceConfig();
        com.jd.live.agent.governance.config.CircuitBreakerConfig config =
                serviceConfig == null ? null : serviceConfig.getCircuitBreaker();
        return config != null && config.isAutoHalfOpenEnabled();
    }

}
