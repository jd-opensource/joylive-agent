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
package com.jd.live.agent.governance.registry;

import com.jd.live.agent.governance.counter.Counter;
import com.jd.live.agent.governance.counter.ServiceCounter;
import com.jd.live.agent.governance.instance.EndpointState;
import com.jd.live.agent.governance.request.ServiceRequest;
import com.jd.live.agent.governance.rule.tag.TagCondition;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * Delegating base class forwarding the complete {@link ServiceEndpoint}, {@link com.jd.live.agent.governance.instance.Endpoint},
 * and {@link com.jd.live.agent.bootstrap.util.Attributes} contract to an underlying {@link ServiceEndpoint}.
 * <p>
 * Framework adapters (such as Spring Cloud {@code ServiceInstance} bridges) can extend this class
 * without duplicating forwarding boilerplate or silently dropping newly added endpoint methods.
 *
 * @since 1.9.2
 */
public class DelegatingServiceEndpoint implements ServiceEndpoint {

    protected final ServiceEndpoint delegate;

    /**
     * Creates a delegating endpoint wrapping the given target.
     *
     * @param delegate the target {@link ServiceEndpoint} (must not be {@code null})
     */
    public DelegatingServiceEndpoint(ServiceEndpoint delegate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate must not be null");
    }

    /**
     * Returns the wrapped {@link ServiceEndpoint}.
     *
     * @return the delegate endpoint
     */
    public ServiceEndpoint getDelegate() {
        return delegate;
    }

    @Override
    public String getId() {
        return delegate.getId();
    }

    @Override
    public String getAddress() {
        return delegate.getAddress();
    }

    @Override
    public String getService() {
        return delegate.getService();
    }

    @Override
    public String getScheme() {
        return delegate.getScheme();
    }

    @Override
    public boolean isSecure() {
        return delegate.isSecure();
    }

    @Override
    public String getHost() {
        return delegate.getHost();
    }

    @Override
    public int getPort() {
        return delegate.getPort();
    }

    @Override
    public URI getUri() {
        return delegate.getUri();
    }

    @Override
    public Map<String, String> getMetadata() {
        return delegate.getMetadata();
    }

    @Override
    public long getTimestamp() {
        return delegate.getTimestamp();
    }

    @Override
    public int getWarmup() {
        return delegate.getWarmup();
    }

    @Override
    public Double getWeightRatio() {
        return delegate.getWeightRatio();
    }

    @Override
    public void setWeightRatio(Double weightRatio) {
        delegate.setWeightRatio(weightRatio);
    }

    @Override
    public int reweight(ServiceRequest request) {
        return delegate.reweight(request);
    }

    @Override
    public Integer getWeight(ServiceRequest request) {
        return delegate.getWeight(request);
    }

    @Override
    public int getWeight(Double value) {
        return delegate.getWeight(value);
    }

    @Override
    public String getLiveSpaceId() {
        return delegate.getLiveSpaceId();
    }

    @Override
    public String getUnit() {
        return delegate.getUnit();
    }

    @Override
    public String getCell() {
        return delegate.getCell();
    }

    @Override
    public String getCloud() {
        return delegate.getCloud();
    }

    @Override
    public String getRegion() {
        return delegate.getRegion();
    }

    @Override
    public String getZone() {
        return delegate.getZone();
    }

    @Override
    public String getCluster() {
        return delegate.getCluster();
    }

    @Override
    public String getLaneSpaceId() {
        return delegate.getLaneSpaceId();
    }

    @Override
    public String getLaneSpaceId(String defaultValue) {
        return delegate.getLaneSpaceId(defaultValue);
    }

    @Override
    public String getLane() {
        return delegate.getLane();
    }

    @Override
    public String getLane(String defaultValue) {
        return delegate.getLane(defaultValue);
    }

    @Override
    public String getGroup() {
        return delegate.getGroup();
    }

    @Override
    public boolean isLiveless() {
        return delegate.isLiveless();
    }

    @Override
    public boolean isLiveSpace(String liveSpaceId) {
        return delegate.isLiveSpace(liveSpaceId);
    }

    @Override
    public boolean isUnit(String unit) {
        return delegate.isUnit(unit);
    }

    @Override
    public boolean isUnit(Set<String> units) {
        return delegate.isUnit(units);
    }

    @Override
    public boolean isUnit(String liveSpaceId, String unit) {
        return delegate.isUnit(liveSpaceId, unit);
    }

    @Override
    public boolean isUnit(String liveSpaceId, Set<String> units) {
        return delegate.isUnit(liveSpaceId, units);
    }

    @Override
    public boolean isCell(String cell) {
        return delegate.isCell(cell);
    }

    @Override
    public boolean isCell(String liveSpaceId, String cell) {
        return delegate.isCell(liveSpaceId, cell);
    }

    @Override
    public boolean isLane(String laneSpaceId, String lane, String defaultSpaceId, String defaultLane) {
        return delegate.isLane(laneSpaceId, lane, defaultSpaceId, defaultLane);
    }

    @Override
    public boolean isRegion(String region) {
        return delegate.isRegion(region);
    }

    @Override
    public boolean isZone(String zone) {
        return delegate.isZone(zone);
    }

    @Override
    public boolean isCloud(String cloud) {
        return delegate.isCloud(cloud);
    }

    @Override
    public boolean isCluster(String cluster) {
        return delegate.isCluster(cluster);
    }

    @Override
    public boolean isGroup(String group) {
        return delegate.isGroup(group);
    }

    @Override
    public String getLabel(String key) {
        return delegate.getLabel(key);
    }

    @Override
    public List<String> getLabels(String key) {
        return delegate.getLabels(key);
    }

    @Override
    public String getLabel(String key, String defaultValue) {
        return delegate.getLabel(key, defaultValue);
    }

    @Override
    public String getLabel(String key, String another, String defaultValue) {
        return delegate.getLabel(key, another, defaultValue);
    }

    @Override
    public EndpointState getState() {
        return delegate.getState();
    }

    @Override
    public boolean isAccessible() {
        return delegate.isAccessible();
    }

    @Override
    public boolean isPort(int port) {
        return delegate.isPort(port);
    }

    @Override
    public boolean predicate() {
        return delegate.predicate();
    }

    @Override
    public boolean match(TagCondition source) {
        return delegate.match(source);
    }

    @Override
    public Counter getCounter(ServiceCounter serviceCounter, com.jd.live.agent.core.util.URI uri, long time) {
        return delegate.getCounter(serviceCounter, uri, time);
    }

    @Override
    public <T> T getAttribute(String key) {
        return delegate.getAttribute(key);
    }

    @Override
    public <T> T getAttributeIfAbsent(String key, Function<String, T> function) {
        return delegate.getAttributeIfAbsent(key, function);
    }

    @Override
    public void setAttribute(String key, Object value) {
        delegate.setAttribute(key, value);
    }

    @Override
    public <T> T removeAttribute(String key) {
        return delegate.removeAttribute(key);
    }

    @Override
    public boolean hasAttribute(String key) {
        return delegate.hasAttribute(key);
    }

    @Override
    public void attributes(BiConsumer<String, Object> consumer) {
        delegate.attributes(consumer);
    }

}
