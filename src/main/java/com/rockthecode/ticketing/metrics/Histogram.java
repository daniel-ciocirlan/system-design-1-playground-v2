package com.rockthecode.ticketing.metrics;

import java.util.concurrent.atomic.LongAdder;

/**
 * A latency histogram is not magic: it is an array of buckets, each counting
 * "how many observations were <= this bound". One shared bucket ladder for the
 * whole app (milliseconds), cumulative counts on read — exactly the shape
 * Prometheus expects, computable into any quantile later, and O(1) to record.
 *
 * why LongAdder and not AtomicLong: observations come from every request thread
 * at once; LongAdder trades a little read cost (we read once per scrape) for
 * uncontended writes.
 */
public final class Histogram {

    /**
     * One ladder for everything: 1ms..10s. A request either fits here or is an outage.
     *
     * why the extra rungs at 75..200: a quantile is INTERPOLATED inside the bucket it
     * lands in, so the ladder needs resolution where the traffic actually lives. Our
     * hottest path is gateway(100ms) + us(~15ms); with a naive 100 -> 250 jump, every
     * booking landed in one bucket and the "p95" read 242ms while the true value was
     * 116ms. Calibrate the ladder to the workload, or the dashboard lies politely.
     */
    public static final long[] BUCKET_BOUNDS_MS =
            {1, 2, 5, 10, 25, 50, 75, 100, 120, 150, 200, 250, 500, 1_000, 2_500, 5_000, 10_000};

    private final LongAdder[] buckets = new LongAdder[BUCKET_BOUNDS_MS.length + 1]; // last = +Inf
    private final LongAdder sum = new LongAdder();
    private final LongAdder count = new LongAdder();

    Histogram() {
        for (int i = 0; i < buckets.length; i++) {
            buckets[i] = new LongAdder();
        }
    }

    public void observe(long millis) {
        int i = 0;
        while (i < BUCKET_BOUNDS_MS.length && millis > BUCKET_BOUNDS_MS[i]) {
            i++;
        }
        buckets[i].increment();
        sum.add(millis);
        count.increment();
    }

    /** Cumulative counts per bucket (Prometheus semantics): bucket[i] = observations <= bounds[i]. */
    long[] cumulativeCounts() {
        long[] cumulative = new long[buckets.length];
        long running = 0;
        for (int i = 0; i < buckets.length; i++) {
            running += buckets[i].sum();
            cumulative[i] = running;
        }
        return cumulative;
    }

    long sum() {
        return sum.sum();
    }

    long count() {
        return count.sum();
    }
}
