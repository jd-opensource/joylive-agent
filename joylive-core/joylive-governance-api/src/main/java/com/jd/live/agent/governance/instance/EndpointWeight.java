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

import java.util.Objects;

/**
 * Warmup and recovery-ratio weight calculator with a lock-free time-window cache.
 * <p>
 * Supports both static instance weights and per-request dynamic weights (such as Dubbo
 * method-level weights) while reacting immediately to {@code baseWeight} or {@code ratio} changes.
 *
 * @since 1.9.2
 */
public final class EndpointWeight {

    /**
     * Default cache window duration in milliseconds.
     */
    public static final long DEFAULT_CACHE_WINDOW_MS = 50L;

    private final int warmup;

    private final long timestamp;

    private final long cacheWindowMs;

    private volatile CacheEntry cache;

    /**
     * Constructs an {@link EndpointWeight} using {@link #DEFAULT_CACHE_WINDOW_MS}.
     *
     * @param warmup    warmup duration in milliseconds
     * @param timestamp instance start timestamp in milliseconds
     */
    public EndpointWeight(int warmup, long timestamp) {
        this(warmup, timestamp, DEFAULT_CACHE_WINDOW_MS);
    }

    /**
     * Constructs an {@link EndpointWeight} with a custom cache window.
     *
     * @param warmup        warmup duration in milliseconds
     * @param timestamp     instance start timestamp in milliseconds
     * @param cacheWindowMs cache window duration in milliseconds ({@code <= 0} disables caching)
     */
    public EndpointWeight(int warmup, long timestamp, long cacheWindowMs) {
        this.warmup = warmup;
        this.timestamp = timestamp;
        this.cacheWindowMs = cacheWindowMs;
    }

    /**
     * Computes the effective weight for the given base weight, recovery ratio, and current timestamp.
     *
     * @param baseWeight base weight (possibly per-method)
     * @param ratio      optional recovery weight ratio multiplier
     * @param now        current timestamp in milliseconds
     * @return effective non-negative weight
     */
    public int compute(int baseWeight, Double ratio, long now) {
        if (baseWeight <= 0) {
            return 0;
        }
        if (cacheWindowMs > 0L) {
            CacheEntry entry = cache;
            if (entry != null
                    && now >= entry.time
                    && now - entry.time < cacheWindowMs
                    && entry.baseWeight == baseWeight
                    && Objects.equals(entry.ratio, ratio)) {
                return entry.effectiveWeight;
            }
        }
        int effective = calculate(baseWeight, timestamp, warmup, ratio, now);
        if (cacheWindowMs > 0L) {
            cache = new CacheEntry(now, baseWeight, ratio, effective);
        }
        return effective;
    }

    /**
     * Calculates the effective weight incorporating warmup progression and recovery ratio.
     *
     * @param baseWeight base weight
     * @param timestamp  instance startup timestamp in milliseconds
     * @param warmupMs   warmup duration in milliseconds
     * @param ratio      optional recovery ratio multiplier
     * @param now        current timestamp in milliseconds
     * @return effective non-negative weight
     */
    public static int calculate(int baseWeight, long timestamp, int warmupMs, Double ratio, long now) {
        if (baseWeight <= 0) {
            return 0;
        }
        int value = warmup(baseWeight, timestamp, warmupMs, now);
        if (value < 0) {
            return 0;
        }
        if (ratio != null) {
            if (ratio < 0.0d) {
                return 0;
            }
            value = (int) (value * ratio);
        }
        return Math.max(1, value);
    }

    /**
     * Calculates the raw warmup-adjusted weight prior to applying recovery ratio or floor clamping.
     *
     * @param weight    initial weight
     * @param timestamp instance startup timestamp in milliseconds
     * @param duration  warmup duration in milliseconds
     * @param now       current timestamp in milliseconds
     * @return warmup-adjusted weight, or {@code -1} when {@code now <= timestamp}
     */
    public static int warmup(int weight, long timestamp, int duration, long now) {
        if (weight <= 0 || timestamp <= 0L || duration <= 0) {
            return weight;
        }
        long span = now - timestamp;
        if (span <= 0L) {
            return -1;
        } else if (span < duration) {
            return (int) (span / ((float) duration / weight));
        }
        return weight;
    }

    /**
     * Immutable cache snapshot ensuring atomic visibility across threads.
     */
    private static final class CacheEntry {

        private final long time;

        private final int baseWeight;

        private final Double ratio;

        private final int effectiveWeight;

        CacheEntry(long time, int baseWeight, Double ratio, int effectiveWeight) {
            this.time = time;
            this.baseWeight = baseWeight;
            this.ratio = ratio;
            this.effectiveWeight = effectiveWeight;
        }
    }

}
