package br.com.scriptping.cleanup;

import br.com.scriptping.availability.AvailabilitySettings;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;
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
            var v=settings.current();
            if (v.flag("cleanup")) cleanup(v.flag("keepRaw") ? System.currentTimeMillis()-v.number("retention")*60000L : Long.MAX_VALUE);
        } else if (enabled) cleanup(keepRaw ? System.currentTimeMillis() - retentionMillis : Long.MAX_VALUE);
    }

    public void cleanup(long cutoff) {
        queue.drain(enqueue -> {
            long cursor = store.cursor();
            // Receipt retention must exceed the configured replay window.
            long receiptsBefore = System.currentTimeMillis() - Duration.ofDays((settings==null ? AvailabilitySettings.seed() : settings.current()).number("receipts")).toMillis();
            enqueue.accept(() -> receipts(enqueue, receiptsBefore));
            enqueue.accept(() -> planRaw(enqueue, cutoff, cursor));
        });
    }

    private void planRaw(Consumer<Runnable> enqueue, long cutoff, long cursor) {
        Long oldest = store.oldest();
        if (oldest == null || oldest >= cutoff) return;
        long end = Math.min(cutoff, store.latest() + 1);
        LOG.info("event=CLEANUP_RAW_SCAN raw_cursor={} oldest_ms={} end_exclusive_ms={}", cursor, oldest, end);
        if (oldest < end) discover(enqueue, cursor, oldest, end, end - oldest);
    }

    private void receipts(Consumer<Runnable> enqueue, long cutoff) {
        int batchSize=settings==null ? this.batchSize : settings.number("cleanupBatch");
        if (store.deleteReceipts(cutoff, batchSize) == batchSize)
            enqueue.accept(() -> receipts(enqueue, cutoff));
    }

    private void discover(Consumer<Runnable> enqueue, long cursor, long start, long end, long window) {
        int batchSize=settings==null ? this.batchSize : settings.number("cleanupBatch");
        long until = start + Math.min(end - start, window);
        List<Long> ids;
        try {
            ids = store.discover(start, until, cursor, batchSize);
        } catch (DataAccessException timeout) {
            if (!isTimeout(timeout) || until - start <= 1) throw timeout;
            long reduced = Math.max(1, (until - start) / 2);
            LOG.warn("event=CLEANUP_DISCOVERY_TIMEOUT window_ms={}", reduced);
            enqueue.accept(() -> discover(enqueue, cursor, start, end, reduced));
            return;
        }
        if (!ids.isEmpty()) enqueue.accept(() -> store.delete(ids));
        long next = ids.size() == batchSize ? start : until;
        if (next < end) enqueue.accept(() -> discover(enqueue, cursor, next, end, window));
    }

    private boolean isTimeout(DataAccessException failure) {
        // PostgreSQL reports JDBC statement cancellation as SQLSTATE 57014.
        return failure instanceof QueryTimeoutException
            || failure.getMostSpecificCause() instanceof SQLException sql && "57014".equals(sql.getSQLState());
    }
}
