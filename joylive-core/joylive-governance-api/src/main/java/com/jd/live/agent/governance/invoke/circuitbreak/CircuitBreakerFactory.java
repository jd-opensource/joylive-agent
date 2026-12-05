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

import com.jd.live.agent.core.extension.annotation.Extensible;
import com.jd.live.agent.governance.policy.service.circuitbreak.CircuitBreakPolicy;

/**
 * Stateless SPI factory seam creating independent {@link CircuitBreaker} sliding-window engines.
 * <p>
 * Implementations must not hold global static registries or cross-instance caches; lifecycle
 * management and recycling belong to {@link CircuitBreakerCoordinator}.
 *
 * @since 1.1.0
 */
@Extensible("CircuitBreakerFactory")
public interface CircuitBreakerFactory {

    /**
     * Creates a new independent {@link CircuitBreaker} engine for the given policy and resource name.
     *
     * @param policy   the immutable circuit break policy configuration
     * @param name     the unique resource identifier
     * @param listener callback notified on state transitions (registered before any initial force-open transition)
     * @return a newly created {@link CircuitBreaker} engine
     */
    CircuitBreaker create(CircuitBreakPolicy policy, String name, CircuitBreakerStateListener listener);

}
