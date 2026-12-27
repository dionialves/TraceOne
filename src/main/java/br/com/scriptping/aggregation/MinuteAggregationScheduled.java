package br.com.scriptping.aggregation;

import br.com.scriptping.availability.AvailabilitySettings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Drain the committed backlog, with one transaction per batch. */
@Service
public class MinuteAggregationScheduled {

    private static final Logger LOG = LoggerFactory.getLogger("routiva.indicators");
    private final MinuteAggregationService summaries;
    private final int pageSize;

    @org.springframework.beans.factory.annotation.Autowired
    private AvailabilitySettings settings;
    @org.springframework.beans.factory.annotation.Autowired
    private AggregationExecutionStore executions;
    public MinuteAggregationScheduled(
        MinuteAggregationService summaries,
        @Value("#{availabilitySettings.number('batch')}")
        int pageSize
    ) {
        if (pageSize < 1 || pageSize > 100000)
            throw new IllegalArgumentException(
                "Aggregation page size must be between 1 and 100000"
            );

        this.summaries = summaries;
        this.pageSize = pageSize;
    }

    private boolean enabled() {
        return (settings == null || settings.current().flag("aggregationEnabled"))
            && !Thread.currentThread().isInterrupted();
    }

    public synchronized void aggregate() {
        if (!enabled()) return;
        long started = System.nanoTime();
        long reference = System.currentTimeMillis();
        Long execution = null;

        try {
            if (executions != null) execution = executions.start(reference);
            long boundary = summaries.committedBoundary();
            Long cursor = null;

            while (enabled()) {
                var batch = summaries.aggregate(boundary, settings == null ? pageSize : settings.number("batch"), reference);
                cursor = batch.cursor();
                if (execution != null) executions.raw(execution, batch);
                LOG.info("event=MINUTE_BATCH_COMMITTED cursor={} boundary={} pings={} summaries={} pending={}",
                    cursor, batch.boundary(), batch.rows(), batch.summaries(), cursor < boundary);
                if (cursor >= boundary) break;
            }

            if (execution != null && cursor != null && cursor >= boundary)
                executions.finishStage(execution, 0, "COMPLETED");

            if (cursor != null && cursor == boundary && settings != null && enabled()) {
                var policy = settings.current();
                // Each transaction remains independently committed; stop between batches.
                for (int level=0; level<AggregationResolution.PROMOTION_SOURCES.size() && enabled(); level++) {
                    int minutes = AggregationResolution.MINUTES.get(level);
                    if (execution != null) executions.phase(execution, minutes);
                    boolean drained = false;
                    for (int chunk=0; chunk<24 && enabled(); chunk++) {
                        var result = summaries.promoteHistoryDetailed(policy, reference, level);
                        if (execution != null && result.advanced()) executions.history(execution, minutes, result);
                        if (result.pending() == 0) {
                            drained = true;
                            break;
                        }
                    }
                    if (execution != null) executions.finishStage(execution, minutes,
                        drained ? "COMPLETED" : enabled() ? "DEFERRED" : "STOPPED");
                }
            }

            boolean completed = enabled();
            if (execution != null) executions.finish(execution, completed ? "COMPLETED" : "STOPPED", null);
            LOG.info("event={} cursor={} boundary={} total_ms={}",
                completed ? "MINUTE_AGGREGATION_COMPLETED" : "MINUTE_AGGREGATION_STOPPED",
                cursor, boundary, (System.nanoTime() - started) / 1000000);

        } catch (RuntimeException e) {
            if (execution != null) {
                try { executions.finish(execution, "FAILED", e.getClass().getSimpleName()); }
                catch (RuntimeException recordingFailure) { e.addSuppressed(recordingFailure); }
            }
            LOG.error("event=MINUTE_AGGREGATION_FAILED next_cycle=retry error={}", e.getClass().getSimpleName(), e);
            throw e;
        }
    }
}
