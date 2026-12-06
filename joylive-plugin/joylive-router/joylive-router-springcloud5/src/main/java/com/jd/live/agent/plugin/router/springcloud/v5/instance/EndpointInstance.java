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
package com.jd.live.agent.plugin.router.springcloud.v5.instance;

import com.jd.live.agent.governance.registry.DelegatingServiceEndpoint;
import com.jd.live.agent.governance.registry.ServiceEndpoint;
import org.springframework.cloud.client.ServiceInstance;

/**
 * Thin Spring Cloud {@link ServiceInstance} adapter backed by {@link DelegatingServiceEndpoint}.
 */
public class EndpointInstance extends DelegatingServiceEndpoint implements ServiceInstance {

    public EndpointInstance(ServiceEndpoint endpoint) {
        super(endpoint);
    }

    @Override
    public String getInstanceId() {
        return delegate.getId();
    }

    @Override
    public String getServiceId() {
        return delegate.getService();
    }

    /**
     * Converts a {@link ServiceEndpoint} to a {@link ServiceInstance}.
     *
     * @param endpoint the endpoint to convert (may be {@code null})
     * @return the converted instance, or {@code null} if input was {@code null}
     */
    public static ServiceInstance convert(ServiceEndpoint endpoint) {
        if (endpoint == null) {
            return null;
        } else if (endpoint instanceof ServiceInstance) {
            return (ServiceInstance) endpoint;
        } else {
            return new EndpointInstance(endpoint);
        }
    }
}
