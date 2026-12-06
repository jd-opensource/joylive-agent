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

import com.jd.live.agent.core.Constants;
import com.jd.live.agent.governance.request.AbstractRpcRequest;
import com.jd.live.agent.governance.request.ServiceRequest;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Deterministic unit tests for {@link Endpoint}, {@link AbstractEndpoint}, and {@link EndpointWeight}.
 */
public class EndpointTest {

    @Test
    void testHotPathPredicatesUseCachedLabelsWithoutBypass() {
        Map<String, String> labels = new HashMap<>();
        labels.put(Constants.LABEL_LIVE_SPACE_ID, "space-1");
        labels.put(Constants.LABEL_UNIT, "unit-1");
        labels.put(Constants.LABEL_CELL, "cell-1");
        labels.put(Constants.LABEL_CLOUD, "cloud-a");
        labels.put(Constants.LABEL_REGION, "cn-north");
        labels.put(Constants.LABEL_ZONE, "az-1");
        labels.put(Constants.LABEL_CLUSTER, "cluster-1");
        labels.put(Constants.LABEL_LANE_SPACE_ID, "ls-1");
        labels.put(Constants.LABEL_LANE, "gray");
        labels.put(Constants.LABEL_SERVICE_GROUP, "g1");
        labels.put(Constants.LABEL_TIMESTAMP, "10000");
        labels.put(Constants.LABEL_WARMUP, "60000");
        labels.put(Constants.LABEL_WEIGHT, "200");

        CountingEndpoint endpoint = new CountingEndpoint("10.0.0.1", 8080, labels);

        for (int i = 0; i < 10; i++) {
            Assertions.assertTrue(endpoint.isLiveSpace("space-1"));
            Assertions.assertTrue(endpoint.isUnit("space-1", "unit-1"));
            Assertions.assertTrue(endpoint.isCell("space-1", "cell-1"));
            Assertions.assertTrue(endpoint.isCloud("cloud-a"));
            Assertions.assertFalse(endpoint.isCloud("cloud-b"));
            Assertions.assertTrue(endpoint.isRegion("cn-north"));
            Assertions.assertFalse(endpoint.isRegion("cn-south"));
            Assertions.assertTrue(endpoint.isZone("az-1"));
            Assertions.assertFalse(endpoint.isZone("az-2"));
            Assertions.assertTrue(endpoint.isCluster("cluster-1"));
            Assertions.assertFalse(endpoint.isCluster("cluster-2"));
            Assertions.assertTrue(endpoint.isLane("ls-1", "gray", "default-ls", "default-lane"));
            Assertions.assertFalse(endpoint.isLane("ls-1", "beta", "default-ls", "default-lane"));
            Assertions.assertEquals("ls-1", endpoint.getLaneSpaceId("fallback-ls"));
            Assertions.assertEquals("gray", endpoint.getLane("fallback-lane"));
            Assertions.assertTrue(endpoint.isGroup("g1"));
            Assertions.assertEquals(10000L, endpoint.getTimestamp());
            Assertions.assertEquals(60000, endpoint.getWarmup());
            Assertions.assertEquals(Integer.valueOf(200), endpoint.getWeight((ServiceRequest) null));
            Assertions.assertEquals("10.0.0.1:8080", endpoint.getId());
        }

        // Every label must have been read from the underlying map exactly once.
        for (String key : labels.keySet()) {
            Assertions.assertEquals(1, endpoint.readCount(key), "Label should be cached after first read: " + key);
        }
    }

    @Test
    void testUnsetTopologyLabelsMatchWildcardAndFallbackDefaults() {
        CountingEndpoint endpoint = new CountingEndpoint("10.0.0.2", 8080, new HashMap<>());

        for (int i = 0; i < 5; i++) {
            Assertions.assertTrue(endpoint.isRegion("cn-north"));
            Assertions.assertTrue(endpoint.isZone("az-1"));
            Assertions.assertTrue(endpoint.isCloud("cloud-a"));
            Assertions.assertTrue(endpoint.isCluster("cluster-1"));
            Assertions.assertEquals("def-space", endpoint.getLaneSpaceId("def-space"));
            Assertions.assertEquals("def-lane", endpoint.getLane("def-lane"));
            Assertions.assertTrue(endpoint.isLane("def-space", "def-lane", "def-space", "def-lane"));
        }

        Assertions.assertEquals(1, endpoint.readCount(Constants.LABEL_REGION));
        Assertions.assertEquals(1, endpoint.readCount(Constants.LABEL_ZONE));
        Assertions.assertEquals(1, endpoint.readCount(Constants.LABEL_CLOUD));
        Assertions.assertEquals(1, endpoint.readCount(Constants.LABEL_CLUSTER));
        Assertions.assertEquals(1, endpoint.readCount(Constants.LABEL_LANE_SPACE_ID));
        Assertions.assertEquals(1, endpoint.readCount(Constants.LABEL_LANE));
    }

    @Test
    void testEndpointWeightWarmupProgressionAndBoundaries() {
        long start = 10000L;
        int warmup = 10000;

        // Before/at startup timestamp -> effective weight is 0 even with a recovery ratio
        Assertions.assertEquals(-1, EndpointWeight.warmup(100, start, warmup, start));
        Assertions.assertEquals(0, EndpointWeight.calculate(100, start, warmup, null, start));
        Assertions.assertEquals(0, EndpointWeight.calculate(100, start, warmup, 0.5d, start));

        // Mid warmup: 50% elapsed -> weight 50; with 0.2 recovery ratio -> weight 10
        Assertions.assertEquals(50, EndpointWeight.calculate(100, start, warmup, null, start + 5000L));
        Assertions.assertEquals(10, EndpointWeight.calculate(100, start, warmup, 0.2d, start + 5000L));

        // Very small positive warmup or ratio floors at 1 (non-zero)
        Assertions.assertEquals(1, EndpointWeight.calculate(100, start, warmup, 0.001d, start + 100L));

        // After warmup finishes -> full base weight
        Assertions.assertEquals(100, EndpointWeight.calculate(100, start, warmup, null, start + 10000L));
        Assertions.assertEquals(30, EndpointWeight.calculate(100, start, warmup, 0.3d, start + 20000L));

        // Non-positive base weight or negative ratio -> 0
        Assertions.assertEquals(0, EndpointWeight.calculate(0, start, warmup, null, start + 20000L));
        Assertions.assertEquals(0, EndpointWeight.calculate(-10, start, warmup, null, start + 20000L));
        Assertions.assertEquals(0, EndpointWeight.calculate(100, start, warmup, -0.5d, start + 20000L));
    }

    @Test
    void testReweightReactsImmediatelyToWeightRatioAndCacheWindow() {
        long start = 10000L;
        Map<String, String> labels = new HashMap<>();
        labels.put(Constants.LABEL_TIMESTAMP, String.valueOf(start));
        labels.put(Constants.LABEL_WARMUP, "1000");
        labels.put(Constants.LABEL_WEIGHT, "100");

        CountingEndpoint endpoint = new CountingEndpoint("10.0.0.3", 8080, labels);

        // At t = start + 500ms -> warmup weight is 50
        Assertions.assertEquals(50, endpoint.reweight(null, start + 500L));

        // Within 50ms window with SAME ratio (null) -> returns cached 50
        Assertions.assertEquals(50, endpoint.reweight(null, start + 540L));

        // Within 50ms window, changing weightRatio MUST take effect immediately!
        endpoint.setWeightRatio(0.2d);
        Assertions.assertEquals(10, endpoint.reweight(null, start + 540L));

        // Clearing weightRatio back to null MUST also take effect immediately!
        endpoint.setWeightRatio(null);
        Assertions.assertEquals(54, endpoint.reweight(null, start + 540L));

        // After 50ms window expires (at start + 600ms), warmup progression updates
        Assertions.assertEquals(60, endpoint.reweight(null, start + 600L));
    }

    @Test
    void testReweightUsesOverriddenWeightRatio() {
        CountingEndpoint endpoint = new CountingEndpoint("10.0.0.3", 8080, new HashMap<>()) {
            @Override
            public Double getWeightRatio() {
                return 0.2d;
            }
        };

        Assertions.assertEquals(20, endpoint.reweight(null));
    }

    @Test
    void testReweightSupportsPerMethodDynamicWeightLikeDubbo() {
        long start = 10000L;
        Map<String, String> labels = new HashMap<>();
        labels.put(Constants.LABEL_TIMESTAMP, String.valueOf(start));
        labels.put(Constants.LABEL_WARMUP, "10000");

        Map<String, Integer> methodWeights = new HashMap<>();
        methodWeights.put("fastMethod", 200);
        methodWeights.put("slowMethod", 50);

        DynamicWeightEndpoint endpoint = new DynamicWeightEndpoint("10.0.0.4", 20880, labels, methodWeights);

        ServiceRequest fastReq = new StubMethodRequest("fastMethod");
        ServiceRequest slowReq = new StubMethodRequest("slowMethod");

        // At 50% warmup (t = start + 5000ms): fastMethod -> 100, slowMethod -> 25 (same timestamp!)
        Assertions.assertEquals(100, endpoint.reweight(fastReq, start + 5000L));
        Assertions.assertEquals(25, endpoint.reweight(slowReq, start + 5000L));

        // After warmup completes (t = start + 15000ms): fastMethod -> 200, slowMethod -> 50
        Assertions.assertEquals(200, endpoint.reweight(fastReq, start + 15000L));
        Assertions.assertEquals(50, endpoint.reweight(slowReq, start + 15000L));

        // With recovery ratio 0.5: fastMethod -> 100, slowMethod -> 25
        endpoint.setWeightRatio(0.5d);
        Assertions.assertEquals(100, endpoint.reweight(fastReq, start + 15000L));
        Assertions.assertEquals(25, endpoint.reweight(slowReq, start + 15000L));
    }

    /**
     * Test endpoint counting every {@link #getLabel(String)} invocation per key.
     */
    private static class CountingEndpoint extends AbstractEndpoint {

        private final String host;

        private final int port;

        private final Map<String, String> labels;

        private final Map<String, AtomicInteger> reads = new ConcurrentHashMap<>();

        CountingEndpoint(String host, int port, Map<String, String> labels) {
            this.host = host;
            this.port = port;
            this.labels = labels;
        }

        int readCount(String key) {
            AtomicInteger counter = reads.get(key);
            return counter == null ? 0 : counter.get();
        }

        @Override
        public String getHost() {
            return host;
        }

        @Override
        public int getPort() {
            return port;
        }

        @Override
        public String getLabel(String key) {
            reads.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
            return labels.get(key);
        }

        @Override
        public EndpointState getState() {
            return EndpointState.HEALTHY;
        }
    }

    /**
     * Test endpoint simulating Dubbo's per-method weight override.
     */
    private static final class DynamicWeightEndpoint extends CountingEndpoint {

        private final Map<String, Integer> methodWeights;

        DynamicWeightEndpoint(String host, int port, Map<String, String> labels, Map<String, Integer> methodWeights) {
            super(host, port, labels);
            this.methodWeights = methodWeights;
        }

        @Override
        public Integer getWeight(ServiceRequest request) {
            if (request != null && request.getMethod() != null) {
                Integer weight = methodWeights.get(request.getMethod());
                if (weight != null) {
                    return weight;
                }
            }
            return DEFAULT_WEIGHT;
        }
    }

    /**
     * Minimal {@link ServiceRequest} carrying a method name.
     */
    private static final class StubMethodRequest extends AbstractRpcRequest<Object> {

        StubMethodRequest(String method) {
            super(new Object(), "demo-service", null, "/", method, null, null);
        }
    }

}
