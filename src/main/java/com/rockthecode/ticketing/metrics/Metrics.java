package com.rockthecode.ticketing.metrics;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.LongSupplier;

/**
 * The whole metrics system, hand-rolled: counters are adders, gauges are
 * suppliers, histograms are bucket arrays, and /metrics is a page of text in
 * the Prometheus exposition format. No agent, no library — the entire distance
 * from "my code did a thing" to "a dashboard shows it" is this file.
 *
 * Two rules keep it honest:
 *  - a series is (name + labels); labels are for LOW-cardinality dimensions
 *    (route patterns, outcomes) — never ids, paths, or anything user-shaped.
 *  - rendering only reads memory. Anything DB-derived is pushed into a gauge by
 *    whoever owns that data on their own clock; the scrape itself must stay
 *    cheap and dependency-free (see the // why on gauges below).
 */
public final class Metrics {

    /** A series: metric name + label pairs, e.g. http_requests_total{method="GET",route="/v1/events"}. */
    private record Series(String name, String labels) implements Comparable<Series> {
        @Override
        public int compareTo(Series other) {
            int byName = name.compareTo(other.name);
            return byName != 0 ? byName : labels.compareTo(other.labels);
        }
    }

    private final ConcurrentMap<Series, java.util.concurrent.atomic.LongAdder> counters = new ConcurrentHashMap<>();
    private final ConcurrentMap<Series, Histogram> histograms = new ConcurrentHashMap<>();
    // why suppliers and not stored values: a gauge is a QUESTION ("how many
    // connections are active NOW?"), answered at scrape time by whoever holds the
    // live number — the Hikari pool bean, an AtomicLong a worker refreshes, a clock.
    private final ConcurrentMap<Series, LongSupplier> gauges = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, String> helpText = new ConcurrentHashMap<>();

    public void describe(String name, String help) {
        helpText.put(name, help);
    }

    public void increment(String name, String... labelPairs) {
        add(name, 1, labelPairs);
    }

    public void add(String name, long delta, String... labelPairs) {
        counters.computeIfAbsent(new Series(name, renderLabels(labelPairs)),
                s -> new java.util.concurrent.atomic.LongAdder()).add(delta);
    }

    public void observe(String name, long millis, String... labelPairs) {
        histograms.computeIfAbsent(new Series(name, renderLabels(labelPairs)),
                s -> new Histogram()).observe(millis);
    }

    public void gauge(String name, LongSupplier value, String... labelPairs) {
        gauges.put(new Series(name, renderLabels(labelPairs)), value);
    }

    /** The scrape: every series, rendered as Prometheus text format 0.0.4. */
    public String render() {
        StringBuilder out = new StringBuilder(8 * 1024);

        renderFamily(out, "counter", new TreeMap<>(counters),
                (sb, series, adder) -> line(sb, series.name(), series.labels(), adder.sum()));

        renderFamily(out, "gauge", new TreeMap<>(gauges),
                (sb, series, supplier) -> line(sb, series.name(), series.labels(), supplier.getAsLong()));

        renderFamily(out, "histogram", new TreeMap<>(histograms), (sb, series, histogram) -> {
            long[] cumulative = histogram.cumulativeCounts();
            for (int i = 0; i < Histogram.BUCKET_BOUNDS_MS.length; i++) {
                line(sb, series.name() + "_bucket",
                        withLabel(series.labels(), "le", String.valueOf(Histogram.BUCKET_BOUNDS_MS[i])),
                        cumulative[i]);
            }
            line(sb, series.name() + "_bucket", withLabel(series.labels(), "le", "+Inf"),
                    cumulative[cumulative.length - 1]);
            line(sb, series.name() + "_sum", series.labels(), histogram.sum());
            line(sb, series.name() + "_count", series.labels(), histogram.count());
        });

        return out.toString();
    }

    private interface SeriesRenderer<T> {
        void render(StringBuilder out, Series series, T value);
    }

    private <T> void renderFamily(StringBuilder out, String type, TreeMap<Series, T> family,
                                  SeriesRenderer<T> renderer) {
        String lastName = null;
        for (Map.Entry<Series, T> entry : family.entrySet()) {
            String name = entry.getKey().name();
            if (!name.equals(lastName)) {
                String help = helpText.get(name);
                if (help != null) {
                    out.append("# HELP ").append(name).append(' ').append(help).append('\n');
                }
                out.append("# TYPE ").append(name).append(' ').append(type).append('\n');
                lastName = name;
            }
            renderer.render(out, entry.getKey(), entry.getValue());
        }
    }

    private static void line(StringBuilder out, String name, String labels, long value) {
        out.append(name).append(labels).append(' ').append(value).append('\n');
    }

    /** ("method","GET","route","/v1/events") -> {method="GET",route="/v1/events"} — sorted, stable. */
    private static String renderLabels(String... labelPairs) {
        if (labelPairs.length == 0) {
            return "";
        }
        if (labelPairs.length % 2 != 0) {
            throw new IllegalArgumentException("label pairs must be (name, value) pairs");
        }
        TreeMap<String, String> sorted = new TreeMap<>();
        for (int i = 0; i < labelPairs.length; i += 2) {
            sorted.put(labelPairs[i], labelPairs[i + 1]);
        }
        List<String> rendered = new ArrayList<>(sorted.size());
        sorted.forEach((k, v) -> rendered.add(k + "=\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\""));
        return "{" + String.join(",", rendered) + "}";
    }

    /** Splices one more label into an already-rendered label set (for histogram "le"). */
    private static String withLabel(String labels, String name, String value) {
        String pair = name + "=\"" + value + "\"";
        return labels.isEmpty() ? "{" + pair + "}" : labels.substring(0, labels.length() - 1) + "," + pair + "}";
    }
}
