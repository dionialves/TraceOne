package br.com.scriptping.aggregation;

import java.util.List;

/** Supported durable history resolutions, in increasing order. */
public final class AggregationResolution {
    private AggregationResolution() {}
    public static final List<Integer> MINUTES = List.of(1, 2, 5);
    /** Historical resolutions above five minutes remain readable, never writable by promotion. */
    static final List<Integer> READABLE_MINUTES = List.of(1, 2, 5, 10, 15, 30, 60, 180, 360, 720, 1440, 2880);
    /** The active terminal resolution is permanent. */
    public static final List<Integer> PROMOTION_SOURCES = List.copyOf(MINUTES.subList(0, MINUTES.size()-1));
    static final List<Long> MILLIS = READABLE_MINUTES.stream().map(m -> m * 60_000L).toList();
    static final List<Long> PROMOTION_SOURCE_MILLIS = PROMOTION_SOURCES.stream().map(m -> m * 60_000L).toList();
    static long floor(long time, long size) { return Math.floorDiv(time, size) * size; }
    static long ceil(long time, long size) { return -floor(-time, size); }
    static long lcm(long a, long b) {
        long x=a,y=b;
        while(y!=0) { long r=x%y; x=y; y=r; }
        return a/x*b;
    }
}
