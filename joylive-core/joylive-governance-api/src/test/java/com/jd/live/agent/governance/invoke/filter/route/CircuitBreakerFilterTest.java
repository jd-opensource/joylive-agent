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

import com.jd.live.agent.core.Constants;
import com.jd.live.agent.governance.instance.AbstractEndpoint;
import com.jd.live.agent.governance.instance.Endpoint;
import com.jd.live.agent.governance.instance.EndpointState;
import com.jd.live.agent.governance.invoke.InvocationContext;
import com.jd.live.agent.governance.invoke.OutboundInvocation;
import com.jd.live.agent.governance.invoke.RouteTarget;
import com.jd.live.agent.governance.invoke.circuitbreak.CircuitBreakSession;
import com.jd.live.agent.governance.invoke.circuitbreak.CircuitBreakerCoordinator;
import com.jd.live.agent.governance.invoke.filter.RouteFilterChain;
import com.jd.live.agent.governance.invoke.loadbalance.randomweight.RandomWeightLoadBalancer;
import com.jd.live.agent.governance.invoke.metadata.ServiceMetadata;
import com.jd.live.agent.governance.policy.PolicySupplier;
import com.jd.live.agent.governance.policy.service.ServicePolicy;
import com.jd.live.agent.governance.policy.service.circuitbreak.CircuitBreakPolicy;
import com.jd.live.agent.governance.request.ServiceRequest.OutboundRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CircuitBreakerFilterTest {

    private final Endpoint recovering = new TestEndpoint("recovering", "100");
    private final Endpoint healthy = new TestEndpoint("healthy", "50");
    private final RandomWeightLoadBalancer loadBalancer = new RandomWeightLoadBalancer();
    private final CircuitBreakerFilter filter = new CircuitBreakerFilter();
    private final ServicePolicy policy = new ServicePolicy();

    @BeforeEach
    void setUp() throws ReflectiveOperationException {
        policy.setCircuitBreakPolicies(Collections.singletonList(new CircuitBreakPolicy()));
        CircuitBreakSession recoverySession = mock(CircuitBreakSession.class);
        when(recoverySession.isAllowed()).thenReturn(true);
        when(recoverySession.hasEndpointAdjustments()).thenReturn(true);
        when(recoverySession.isEndpointAllowed(recovering.getId())).thenReturn(true);
        when(recoverySession.isEndpointAllowed(healthy.getId())).thenReturn(true);
        when(recoverySession.getRecoveryRatio(recovering.getId())).thenReturn(0.2d);

        CircuitBreakSession normalSession = mock(CircuitBreakSession.class);
        when(normalSession.isAllowed()).thenReturn(true);

        CircuitBreakerCoordinator coordinator = mock(CircuitBreakerCoordinator.class);
        when(coordinator.enter(anyList(), eq("/"), eq("recover"), anyList())).thenReturn(recoverySession);
        when(coordinator.enter(anyList(), eq("/"), eq("normal"), anyList())).thenReturn(normalSession);
        Field field = CircuitBreakerFilter.class.getDeclaredField("coordinator");
        field.setAccessible(true);
        field.set(filter, coordinator);
    }

    @Test
    void interleavedInvocationDoesNotClearRecoveryWeight() {
        TestInvocation recovery = newInvocation("recover");
        filter.filter(recovery, chain(call -> {
            TestInvocation normal = newInvocation("normal");
            filter.filter(normal, chain(other -> assertSame(recovering, elect(other))));
            assertSame(healthy, elect(call));
        }));
    }

    @Test
    void removingPolicyLeavesEndpointAtFullWeightOnRetry() {
        TestInvocation call = newInvocation("recover");
        filter.filter(call, chain(first -> assertSame(healthy, elect(first))));

        policy.setCircuitBreakPolicies(null);
        call.resetOnRetry();
        call.setRouteTarget(newRouteTarget());
        filter.filter(call, chain(retry -> assertSame(recovering, elect(retry))));
    }

    private TestInvocation newInvocation(String method) {
        TestInvocation invocation = new TestInvocation(policy, method);
        invocation.setRouteTarget(newRouteTarget());
        return invocation;
    }

    private RouteTarget newRouteTarget() {
        return RouteTarget.forward(new ArrayList<>(Arrays.asList(recovering, healthy)));
    }

    private Endpoint elect(OutboundInvocation<?> invocation) {
        List<? extends Endpoint> endpoints = invocation.getRouteTarget().getEndpoints();
        return loadBalancer.elect(endpoints, null, invocation).getTarget();
    }

    private static RouteFilterChain chain(Consumer<OutboundInvocation<?>> action) {
        return new RouteFilterChain() {
            @Override
            public <T extends OutboundRequest> void filter(OutboundInvocation<T> invocation) {
                action.accept(invocation);
            }
        };
    }

    private static class TestInvocation extends OutboundInvocation<OutboundRequest> {
        TestInvocation(ServicePolicy policy, String method) {
            super(mock(OutboundRequest.class), context());
            serviceMetadata = ServiceMetadata.builder().servicePolicy(policy).path("/").method(method).build();
        }

        @Override
        protected void parsePolicy() {
            // Supply policy metadata directly for the route filter.
        }

        @Override
        public Random getRandom() {
            return new Random() {
                @Override
                public int nextInt(int bound) {
                    // Select the first endpoint at weight 100, and the second when the first is reduced to 20.
                    return Math.min(30, bound - 1);
                }
            };
        }

        private static InvocationContext context() {
            InvocationContext context = mock(InvocationContext.class);
            when(context.getPolicySupplier()).thenReturn(mock(PolicySupplier.class));
            return context;
        }
    }

    private static class TestEndpoint extends AbstractEndpoint {
        private final String host;
        private final String weight;

        TestEndpoint(String host, String weight) {
            this.host = host;
            this.weight = weight;
        }

        @Override
        public String getHost() {
            return host;
        }

        @Override
        public int getPort() {
            return 80;
        }

        @Override
        public String getLabel(String key) {
            return Constants.LABEL_WEIGHT.equals(key) ? weight : null;
        }

        @Override
        public EndpointState getState() {
            return EndpointState.HEALTHY;
        }
    }
}
