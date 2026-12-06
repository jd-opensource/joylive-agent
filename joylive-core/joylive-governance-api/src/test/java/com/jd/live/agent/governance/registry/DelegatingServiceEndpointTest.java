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

import com.jd.live.agent.core.Constants;
import com.jd.live.agent.governance.instance.EndpointState;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Unit tests verifying complete forwarding and cache preservation in {@link DelegatingServiceEndpoint}.
 */
public class DelegatingServiceEndpointTest {

    @Test
    void testDelegatesAllPropertiesPredicatesAndAttributesWithoutBypassingCache() {
        Map<String, String> metadata = new HashMap<>();
        metadata.put(Constants.LABEL_LIVE_SPACE_ID, "ls-live");
        metadata.put(Constants.LABEL_UNIT, "u1");
        metadata.put(Constants.LABEL_CELL, "c1");
        metadata.put(Constants.LABEL_CLOUD, "jdcloud");
        metadata.put(Constants.LABEL_REGION, "bj");
        metadata.put(Constants.LABEL_ZONE, "az1");
        metadata.put(Constants.LABEL_CLUSTER, "k8s-1");
        metadata.put(Constants.LABEL_LANE_SPACE_ID, "lane-space");
        metadata.put(Constants.LABEL_LANE, "canary");
        metadata.put(Constants.LABEL_SERVICE_GROUP, "prod");
        metadata.put(Constants.LABEL_TIMESTAMP, "1000");
        metadata.put(Constants.LABEL_WARMUP, "5000");
        metadata.put(Constants.LABEL_WEIGHT, "150");
        metadata.put(Constants.LABEL_SECURE, "true");

        StubServiceEndpoint target = new StubServiceEndpoint("order-service", "10.1.2.3", 8443, metadata, false);
        DelegatingServiceEndpoint delegating = new DelegatingServiceEndpoint(target);

        Assertions.assertSame(target, delegating.getDelegate());
        Assertions.assertEquals("order-service", delegating.getService());
        Assertions.assertEquals("10.1.2.3:8443", delegating.getId());
        Assertions.assertEquals("10.1.2.3:8443", delegating.getAddress());
        Assertions.assertEquals("10.1.2.3", delegating.getHost());
        Assertions.assertEquals(8443, delegating.getPort());
        Assertions.assertEquals("https", delegating.getScheme());
        Assertions.assertTrue(delegating.isSecure());
        Assertions.assertEquals(URI.create("https://10.1.2.3:8443"), delegating.getUri());
        Assertions.assertSame(metadata, delegating.getMetadata());

        // Previously omitted methods in manual EndpointInstance copies
        Assertions.assertEquals(1000L, delegating.getTimestamp());
        Assertions.assertEquals(5000, delegating.getWarmup());
        Assertions.assertEquals("k8s-1", delegating.getCluster());
        Assertions.assertEquals("lane-space", delegating.getLaneSpaceId("fallback"));
        Assertions.assertEquals("canary", delegating.getLane("fallback"));
        Assertions.assertFalse(delegating.predicate());

        // Hot-path predicates hit delegate cache repeatedly without redundant label lookups
        for (int i = 0; i < 5; i++) {
            Assertions.assertTrue(delegating.isRegion("bj"));
            Assertions.assertTrue(delegating.isZone("az1"));
            Assertions.assertTrue(delegating.isCloud("jdcloud"));
            Assertions.assertTrue(delegating.isCluster("k8s-1"));
            Assertions.assertTrue(delegating.isLane("lane-space", "canary", "d1", "d2"));
            Assertions.assertTrue(delegating.isGroup("prod"));
            Assertions.assertTrue(delegating.isUnit("ls-live", "u1"));
            Assertions.assertTrue(delegating.isCell("ls-live", "c1"));
            Assertions.assertTrue(delegating.isPort(8443));
            Assertions.assertTrue(delegating.isAccessible());
        }

        Assertions.assertEquals(1, target.readCount(Constants.LABEL_REGION));
        Assertions.assertEquals(1, target.readCount(Constants.LABEL_ZONE));
        Assertions.assertEquals(1, target.readCount(Constants.LABEL_CLOUD));
        Assertions.assertEquals(1, target.readCount(Constants.LABEL_CLUSTER));
        Assertions.assertEquals(1, target.readCount(Constants.LABEL_LANE_SPACE_ID));
        Assertions.assertEquals(1, target.readCount(Constants.LABEL_LANE));

        // Weight ratio & attributes round-trip through delegate
        delegating.setWeightRatio(0.4d);
        Assertions.assertEquals(Double.valueOf(0.4d), target.getWeightRatio());
        Assertions.assertEquals(Double.valueOf(0.4d), delegating.getWeightRatio());

        delegating.setAttribute("k", "v");
        Assertions.assertEquals("v", target.getAttribute("k"));
        Assertions.assertTrue(delegating.hasAttribute("k"));
        Assertions.assertEquals("v", delegating.removeAttribute("k"));
        Assertions.assertFalse(target.hasAttribute("k"));
    }

    /**
     * Concrete {@link AbstractServiceEndpoint} stub counting label reads.
     */
    private static final class StubServiceEndpoint extends AbstractServiceEndpoint {

        private final String host;

        private final int port;

        private final Map<String, String> metadata;

        private final boolean predicateResult;

        private final Map<String, AtomicInteger> reads = new ConcurrentHashMap<>();

        StubServiceEndpoint(String service, String host, int port, Map<String, String> metadata, boolean predicateResult) {
            super(service);
            this.host = host;
            this.port = port;
            this.metadata = metadata;
            this.predicateResult = predicateResult;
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
        public URI getUri() {
            return URI.create("https://" + host + ":" + port);
        }

        @Override
        public Map<String, String> getMetadata() {
            return metadata;
        }

        @Override
        public String getLabel(String key) {
            reads.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
            return super.getLabel(key);
        }

        @Override
        public EndpointState getState() {
            return EndpointState.HEALTHY;
        }

        @Override
        public boolean predicate() {
            return predicateResult;
        }
    }

}
