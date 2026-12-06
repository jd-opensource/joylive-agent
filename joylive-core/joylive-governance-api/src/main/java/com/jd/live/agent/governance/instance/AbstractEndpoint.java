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
package com.jd.live.agent.governance.instance;

import com.jd.live.agent.bootstrap.util.AbstractAttributes;
import com.jd.live.agent.governance.request.ServiceRequest;

import static com.jd.live.agent.core.util.StringUtils.emptyIfNull;

/**
 * Abstract base implementation of {@link Endpoint} providing unified lazy caching for
 * topology labels, address, warmup parameters, base weight, and lock-free warmup reweighting.
 */
public abstract class AbstractEndpoint extends AbstractAttributes implements Endpoint {

    protected volatile String address;

    protected volatile String group;

    protected volatile String liveSpaceId;

    protected volatile String unit;

    protected volatile String cell;

    protected volatile String cloud;

    protected volatile String cluster;

    protected volatile String laneSpaceId;

    protected volatile String lane;

    protected volatile String region;

    protected volatile String zone;

    protected volatile Long timestamp;

    protected volatile Integer warmup;

    protected volatile Integer weight;

    protected volatile EndpointWeight endpointWeight;

    protected volatile Double weightRatio;

    public AbstractEndpoint() {
    }

    public AbstractEndpoint(String group) {
        this.group = group;
    }

    @Override
    public String getAddress() {
        String result = address;
        if (result == null) {
            result = Endpoint.super.getAddress();
            address = result;
        }
        return result;
    }

    @Override
    public long getTimestamp() {
        Long result = timestamp;
        if (result == null) {
            result = Endpoint.super.getTimestamp();
            timestamp = result;
        }
        return result;
    }

    @Override
    public int getWarmup() {
        Integer result = warmup;
        if (result == null) {
            result = Endpoint.super.getWarmup();
            warmup = result;
        }
        return result;
    }

    @Override
    public Integer getWeight(ServiceRequest request) {
        Integer result = weight;
        if (result == null) {
            result = Endpoint.super.getWeight(request);
            weight = result;
        }
        return result;
    }

    @Override
    public String getLiveSpaceId() {
        String result = liveSpaceId;
        if (result == null) {
            result = emptyIfNull(Endpoint.super.getLiveSpaceId());
            liveSpaceId = result;
        }
        return result;
    }

    @Override
    public String getUnit() {
        String result = unit;
        if (result == null) {
            result = emptyIfNull(Endpoint.super.getUnit());
            unit = result;
        }
        return result;
    }

    @Override
    public String getCell() {
        String result = cell;
        if (result == null) {
            result = emptyIfNull(Endpoint.super.getCell());
            cell = result;
        }
        return result;
    }

    @Override
    public String getCloud() {
        String result = cloud;
        if (result == null) {
            result = emptyIfNull(Endpoint.super.getCloud());
            cloud = result;
        }
        return result;
    }

    @Override
    public String getCluster() {
        String result = cluster;
        if (result == null) {
            result = emptyIfNull(Endpoint.super.getCluster());
            cluster = result;
        }
        return result;
    }

    @Override
    public String getLaneSpaceId() {
        String result = laneSpaceId;
        if (result == null) {
            result = emptyIfNull(Endpoint.super.getLaneSpaceId());
            laneSpaceId = result;
        }
        return result;
    }

    @Override
    public String getLane() {
        String result = lane;
        if (result == null) {
            result = emptyIfNull(Endpoint.super.getLane());
            lane = result;
        }
        return result;
    }

    @Override
    public String getRegion() {
        String result = region;
        if (result == null) {
            result = emptyIfNull(Endpoint.super.getRegion());
            region = result;
        }
        return result;
    }

    @Override
    public String getZone() {
        String result = zone;
        if (result == null) {
            result = emptyIfNull(Endpoint.super.getZone());
            zone = result;
        }
        return result;
    }

    @Override
    public String getGroup() {
        String result = group;
        if (result == null) {
            result = emptyIfNull(Endpoint.super.getGroup());
            group = result;
        }
        return result;
    }

    @Override
    public Double getWeightRatio() {
        return weightRatio;
    }

    @Override
    public void setWeightRatio(Double weightRatio) {
        this.weightRatio = weightRatio;
    }

    @Override
    public int reweight(ServiceRequest request) {
        return reweight(request, System.currentTimeMillis());
    }

    /**
     * Calculates the effective weight at an explicit timestamp, enabling deterministic testing.
     *
     * @param request the service request (used for per-method weight resolution when overridden)
     * @param now     current timestamp in milliseconds
     * @return effective non-negative weight
     */
    public int reweight(ServiceRequest request, long now) {
        EndpointWeight calculator = endpointWeight;
        if (calculator == null) {
            calculator = new EndpointWeight(getWarmup(), getTimestamp());
            endpointWeight = calculator;
        }
        Integer base = getWeight(request);
        return calculator.compute(base == null ? DEFAULT_WEIGHT : base, getWeightRatio(), now);
    }

}
