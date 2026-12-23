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

    public synchronized void aggregate() {
        long started = System.nanoTime();

        try {
            long reference = System.currentTimeMillis();
            long boundary = summaries.committedBoundary();

            MinuteAggregationService.Batch batch;

            do {
                batch = summaries.aggregate(boundary, settings==null ? pageSize : settings.number("batch"), reference);
                LOG.info(
                    "event=MINUTE_BATCH_COMMITTED cursor={} boundary={} pings={} summaries={} pending={}",
                    batch.cursor(),
                    batch.boundary(),
                    batch.rows(),
                    batch.summaries(),
                    batch.cursor() < boundary
                );

            } while (batch.cursor() < boundary && !Thread.currentThread().isInterrupted());

            LOG.info(
                "event=MINUTE_AGGREGATION_COMPLETED cursor={} boundary={} total_ms={}",
                batch.cursor(),
                boundary,
                (System.nanoTime() - started) / 1000000
            );

        } catch (RuntimeException e) {
            LOG.error(
                "event=MINUTE_AGGREGATION_FAILED next_cycle=retry error={}",
                e.getClass().getSimpleName(),
                e
            );
            throw e;
        }
    }
}
