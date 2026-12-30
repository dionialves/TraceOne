package br.com.scriptping.aggregation;

import br.com.scriptping.availability.AvailabilitySettings.Values;

/** Priority order is fixed by the destination resolution. */
record AggregationCycle(int minutes, boolean active, int intervalMs, int delayMs, int batch,
                        int maxRows, int maxBatches, int seconds, int pauseMs,
                        int querySeconds, int transactionSeconds, int lockMs, int windowMinutes) {
    static AggregationCycle of(Values v, int minutes) {
        String key = "cycle" + minutes;
        boolean raw = minutes == 1;
        return new AggregationCycle(minutes, v.flag("aggregationEnabled") && v.flag(key+"Enabled"),
            raw ? v.number("aggregation") : v.number(key+"Interval")*60000,
            raw ? v.number("aggregationDelay") : v.number(key+"Delay")*60000,
            raw ? v.number("batch") : v.number(key+"Batch"), v.number(key+"Rows"),
            v.number(key+"Batches"), v.number(key+"Seconds"), v.number(key+"Pause"),
            v.number(key+"Query"), v.number(key+"Transaction"), v.number(key+"Lock"),
            raw ? 0 : v.number(key+"Window"));
    }

    int source() { return minutes == 1 ? 0 : minutes == 2 ? 1 : 2; }
}
