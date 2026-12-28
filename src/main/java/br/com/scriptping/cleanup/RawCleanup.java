package br.com.scriptping.cleanup;

import br.com.scriptping.availability.AvailabilitySettings;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.stereotype.Service;

@Service
public class RawCleanup {
    private static final Logger LOG = LoggerFactory.getLogger("routiva.indicators");
    private final CleanupStore store;
    private final CleanupQueue queue;
    private final boolean enabled;
    private final boolean keepRaw;
    private final long retentionMillis;
    private final int batchSize;

    @org.springframework.beans.factory.annotation.Autowired
    private AvailabilitySettings settings;

    public RawCleanup(CleanupStore store, CleanupQueue queue,
        @Value("#{availabilitySettings.current().flag('cleanup')}") boolean enabled,
        @Value("#{availabilitySettings.current().flag('keepRaw')}") boolean keepRaw,
        @Value("#{availabilitySettings.number('retention')}") long minutes,
        @Value("#{availabilitySettings.number('cleanupBatch')}") int batchSize) {
        if (minutes < 1 || batchSize < 1 || batchSize > 10000)
            throw new IllegalArgumentException("Expected positive retention and batch size 1..10000");
        this.store = store;
        this.queue = queue;
        this.enabled = enabled;
        this.keepRaw = keepRaw;
        this.retentionMillis = Duration.ofMinutes(minutes).toMillis();
        this.batchSize = batchSize;
    }

    public void cleanup() {
        if (settings != null) {
            var v = settings.current();
            if (v.flag("cleanup")) cleanup(v.flag("keepRaw")
                ? System.currentTimeMillis() - v.number("retention") * 60000L : Long.MAX_VALUE, v, true);
        } else if (enabled) cleanup(keepRaw ? System.currentTimeMillis() - retentionMillis : Long.MAX_VALUE);
    }

    public void cleanup(long cutoff) {
        cleanup(cutoff, settings == null ? AvailabilitySettings.seed() : settings.current(), false);
    }

    private void cleanup(long cutoff, AvailabilitySettings.Values config, boolean automatic) {
        queue.drain(enqueue -> enqueue.accept(() -> run(cutoff, config, automatic)));
    }

    private boolean allowed(AvailabilitySettings.Values config, boolean automatic) {
        if (Thread.currentThread().isInterrupted()) return false;
        if (!automatic || settings == null) return true;
        var current = settings.current();
        return current.flag("cleanup") && current.flag("keepRaw") == config.flag("keepRaw")
            && current.number("retention") == config.number("retention");
    }

    private void run(long cutoff, AvailabilitySettings.Values config, boolean automatic) {
        long started = System.currentTimeMillis();
        long deleted = 0;
        long lastLog = started;
        BooleanSupplier permitted = () -> allowed(config, automatic);
        var limits = new Limits(config, settings == null ? batchSize : config.number("cleanupBatch"));
        LOG.info("event=CLEANUP_RAW_STARTED cutoff_ms={} batch={} window={} timeout_s={}", cutoff,
            limits.batch, limits.window, limits.timeout);
        try {
            if (!allowed(config, automatic)) return;
            var sweep = retry(() -> store.begin(limits.timeout), limits, permitted);
            LOG.info("event=CLEANUP_RAW_SCAN raw_cursor={} scan_id={} floor_id={}", sweep.boundary(), sweep.position(), sweep.floor());
            boolean complete = !sweep.active();
            while (!complete && allowed(config, automatic)) {
                long batchStart = System.currentTimeMillis();
                var step = retry(() -> store.step(cutoff, limits.window, limits.batch, limits.timeout), limits, permitted);
                deleted += step.deleted();
                complete = step.complete();
                long now = System.currentTimeMillis();
                if (step.deleted() > 0 || complete || now - lastLog >= 10_000) {
                    LOG.info("event=CLEANUP_RAW_BATCH deleted={} duration_ms={} total_deleted={} scan_id={} raw_cursor={}",
                        step.deleted(), now - batchStart, deleted, step.position(), step.boundary());
                    lastLog = now;
                }
            }
            if (!complete || !allowed(config, automatic)) {
                LOG.info("event=CLEANUP_RAW_PAUSED total_deleted={}", deleted);
                return;
            }
            LOG.info("event=CLEANUP_RAW_FINISHED total_deleted={} duration_ms={}", deleted, System.currentTimeMillis() - started);
        } catch (CancellationException paused) {
            LOG.info("event=CLEANUP_RAW_PAUSED total_deleted={}", deleted);
            return;
        } catch (RuntimeException failure) {
            LOG.error("event=CLEANUP_RAW_FAILED total_deleted={} duration_ms={} next_cycle=retry",
                deleted, System.currentTimeMillis() - started, failure);
        }

        // Receipt maintenance is independent of the raw sweep and its checkpoint.
        if (!allowed(config, automatic)) return;
        try {
            long receiptsBefore = System.currentTimeMillis() - Duration.ofDays(config.number("receipts")).toMillis();
            while (allowed(config, automatic)) {
                int count = retry(() -> store.deleteReceipts(receiptsBefore, limits.batch, limits.timeout), limits, permitted);
                if (count < limits.batch) break;
            }
        } catch (CancellationException paused) {
            LOG.info("event=CLEANUP_RECEIPTS_PAUSED");
        } catch (RuntimeException failure) {
            LOG.error("event=CLEANUP_RECEIPTS_FAILED next_cycle=retry", failure);
        }
    }

    private static final class Limits {
        int batch, window;
        final int timeout, retries, delay;
        Limits(AvailabilitySettings.Values config, int batch) {
            this.batch = batch;
            window = config.number("cleanupWindow");
            timeout = config.number("cleanupTimeout");
            retries = config.number("cleanupRetries");
            delay = config.number("cleanupRetryDelay");
        }
    }

    private <T> T retry(Supplier<T> operation, Limits limits, BooleanSupplier permitted) {
        for (int attempt = 0; ; attempt++) {
            if (!permitted.getAsBoolean()) throw new CancellationException();
            try {
                return operation.get();
            } catch (DataAccessException failure) {
                if (!isTimeout(failure) || attempt >= limits.retries) throw failure;
                limits.batch = Math.max(1, limits.batch / 2);
                limits.window = Math.max(1, limits.window / 2);
                LOG.warn("event=CLEANUP_RAW_TIMEOUT attempt={} next_batch={} window_ids={}",
                    attempt + 1, limits.batch, limits.window);
                try {
                    Thread.sleep(limits.delay * 1000L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw failure;
                }
            }
        }
    }

    private boolean isTimeout(DataAccessException failure) {
        return failure instanceof QueryTimeoutException
            || failure.getMostSpecificCause() instanceof SQLException sql && "57014".equals(sql.getSQLState());
    }
}
