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
package com.jd.live.agent.governance.invoke.filter.route;

import com.jd.live.agent.core.extension.ExtensionInitializer;
import com.jd.live.agent.core.extension.annotation.Extension;
import com.jd.live.agent.core.inject.annotation.Inject;
import com.jd.live.agent.core.inject.annotation.Injectable;
import com.jd.live.agent.core.util.time.Timer;
import com.jd.live.agent.governance.annotation.ConditionalOnFlowControlEnabled;
import com.jd.live.agent.governance.config.CircuitBreakerConfig;
import com.jd.live.agent.governance.config.GovernanceConfig;
import com.jd.live.agent.governance.config.ServiceConfig;
import com.jd.live.agent.governance.instance.Endpoint;
import com.jd.live.agent.governance.invoke.OutboundInvocation;
import com.jd.live.agent.governance.invoke.OutboundListener;
import com.jd.live.agent.governance.invoke.RouteTarget;
import com.jd.live.agent.governance.invoke.circuitbreak.CircuitBreakSession;
import com.jd.live.agent.governance.invoke.circuitbreak.CircuitBreakerCoordinator;
import com.jd.live.agent.governance.invoke.circuitbreak.CircuitBreakerFactory;
import com.jd.live.agent.governance.invoke.filter.RouteFilter;
import com.jd.live.agent.governance.invoke.filter.RouteFilterChain;
import com.jd.live.agent.governance.invoke.metadata.ServiceMetadata;
import com.jd.live.agent.governance.policy.live.FaultType;
import com.jd.live.agent.governance.policy.service.ServicePolicy;
import com.jd.live.agent.governance.policy.service.circuitbreak.CircuitBreakPolicy;
import com.jd.live.agent.governance.policy.service.circuitbreak.DegradeConfig;
import com.jd.live.agent.governance.policy.service.exception.ErrorParser;
import com.jd.live.agent.governance.request.ServiceRequest.OutboundRequest;
import com.jd.live.agent.governance.response.ServiceResponse;

import java.util.AbstractList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Thin {@link RouteFilter} adapter delegating circuit breaking, quarantine filtering,
 * protection mode, and recovery ramps to {@link CircuitBreakerCoordinator}.
 *
 * @since 1.1.0
 */
@Injectable
@Extension(value = "CircuitBreakerFilter", order = RouteFilter.ORDER_CIRCUIT_BREAKER)
@ConditionalOnFlowControlEnabled
public class CircuitBreakerFilter implements RouteFilter, ExtensionInitializer {

    @Inject
    private Map<String, CircuitBreakerFactory> factories;

    @Inject
    private Map<String, ErrorParser> errorParsers;

    @Inject(nullable = true)
    private CircuitBreakerFactory defaultFactory;

    @Inject(GovernanceConfig.COMPONENT_GOVERNANCE_CONFIG)
    private GovernanceConfig governanceConfig;

    @Inject(Timer.COMPONENT_TIMER)
    private Timer timer;

    private CircuitBreakerCoordinator coordinator;

    @Override
    public void initialize() {
        CircuitBreakerConfig config = governanceConfig.getServiceConfig().getCircuitBreaker();
        String defaultType = config.getType();
        this.coordinator = new CircuitBreakerCoordinator(
                type -> resolveFactory(type, defaultType),
                name -> errorParsers == null ? null : errorParsers.get(name),
                System::currentTimeMillis,
                bound -> ThreadLocalRandom.current().nextInt(bound),
                config.getExpireTime(),
                config.isLoggingEnabled());
        scheduleRecycle(config.getCleanInterval());
    }

    @Override
    public <T extends OutboundRequest> void filter(OutboundInvocation<T> invocation, RouteFilterChain chain) {
        ServiceMetadata metadata = invocation.getServiceMetadata();
        ServicePolicy servicePolicy = metadata.getServicePolicy();
        List<CircuitBreakPolicy> policies = servicePolicy == null ? null : servicePolicy.getCircuitBreakPolicies();
        if (policies != null && !policies.isEmpty()) {
            T request = invocation.getRequest();
            for (CircuitBreakPolicy policy : policies) {
                request.addErrorPolicy(policy);
            }
            RouteTarget target = invocation.getRouteTarget();
            CircuitBreakSession session = coordinator.enter(
                    policies,
                    metadata.getPath(),
                    metadata.getMethod(),
                    EndpointIdView.of(target.getEndpoints()));
            if (!session.isAllowed()) {
                rejectOrDegrade(session.getRejectedPolicy(), invocation);
            }
            if (session.hasEndpointAdjustments()) {
                target.filter(endpoint -> {
                    String id = endpoint.getId();
                    if (!session.isEndpointAllowed(id)) {
                        return false;
                    }
                    Double ratio = session.getRecoveryRatio(id);
                    if (ratio != null) {
                        endpoint.setWeightRatio(ratio);
                    }
                    return true;
                });
            }
            invocation.addListener(new SessionOutboundListener(session));
        }
        chain.filter(invocation);
    }

    private CircuitBreakerFactory resolveFactory(String realizeType, String defaultType) {
        String key = (realizeType == null || realizeType.isEmpty()) ? defaultType : realizeType;
        CircuitBreakerFactory factory = (key != null && factories != null) ? factories.get(key) : null;
        return factory != null ? factory : defaultFactory;
    }

    private void rejectOrDegrade(CircuitBreakPolicy policy, OutboundInvocation<?> invocation) {
        DegradeConfig config = policy.getDegradeConfig();
        if (config == null) {
            throw FaultType.CIRCUIT_BREAK.reject("The traffic circuit break policy rejected the request.");
        }
        ServiceConfig serviceConfig = invocation.getContext().getGovernanceConfig().getServiceConfig();
        config.setDefaultContentTypeFunc(serviceConfig::getDefaultResultClass);
        throw FaultType.CIRCUIT_BREAK.degrade("The circuit break policy triggers a degrade response.", config);
    }

    private void scheduleRecycle(long cleanIntervalMs) {
        if (timer != null && cleanIntervalMs > 0L) {
            timer.delay("Recycle-CircuitBreaker", cleanIntervalMs, () -> {
                coordinator.recycle();
                scheduleRecycle(cleanIntervalMs);
            });
        }
    }

    /**
     * Zero-copy random-access view exposing endpoint identifiers without copying the list.
     */
    private static final class EndpointIdView extends AbstractList<String> implements RandomAccess {

        private final List<? extends Endpoint> endpoints;

        private EndpointIdView(List<? extends Endpoint> endpoints) {
            this.endpoints = endpoints;
        }

        static List<String> of(List<? extends Endpoint> endpoints) {
            return endpoints == null || endpoints.isEmpty() ? Collections.emptyList() : new EndpointIdView(endpoints);
        }

        @Override
        public String get(int index) {
            return endpoints.get(index).getId();
        }

        @Override
        public int size() {
            return endpoints.size();
        }
    }

    /**
     * Outbound listener forwarding election and completion callbacks to a {@link CircuitBreakSession}.
     */
    private static final class SessionOutboundListener implements OutboundListener {

        private final CircuitBreakSession session;

        SessionOutboundListener(CircuitBreakSession session) {
            this.session = session;
        }

        @Override
        public boolean onElect(Endpoint endpoint, OutboundInvocation<?> invocation) {
            return endpoint == null || session.elect(endpoint.getId());
        }

        @Override
        public void onSuccess(Endpoint endpoint, OutboundInvocation<?> invocation, ServiceResponse response) {
            OutboundRequest request = invocation.getRequest();
            session.onSuccess(request.getDuration(), response, request.getErrorFunction());
        }

        @Override
        public void onFailure(Endpoint endpoint, OutboundInvocation<?> invocation, Throwable throwable) {
            OutboundRequest request = invocation.getRequest();
            session.onFailure(request.getDuration(), throwable, request.getErrorFunction());
        }
    }

}
