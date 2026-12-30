package br.com.scriptping.availability;

import br.com.scriptping.aggregation.MinuteAggregationService;
import br.com.scriptping.cleanup.CleanupExecutionStore;
import br.com.scriptping.cleanup.RawCleanup;
import java.time.*;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

@Component
class AvailabilitySchedules {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger("routiva.indicators");
    private final AvailabilitySettings settings;
    private final TaskScheduler cleanupScheduler;
    private final RawCleanup cleanup;
    private final MinuteAggregationService summaries;
    private final CleanupExecutionStore executions;
    private ScheduledFuture<?> clean;
    private final AtomicBoolean running = new AtomicBoolean();

    AvailabilitySchedules(AvailabilitySettings settings, @org.springframework.beans.factory.annotation.Qualifier("cleanupScheduler") TaskScheduler cleanupScheduler,
                          RawCleanup cleanup, MinuteAggregationService summaries, CleanupExecutionStore executions) {
        this.settings=settings;
        this.cleanupScheduler=cleanupScheduler;
        this.cleanup=cleanup;
        this.summaries=summaries;
        this.executions=executions;
    }

    @jakarta.annotation.PostConstruct
    void start() { schedule(null); }

    @EventListener
    synchronized void changed(AvailabilitySettings.Changed event) { schedule(event.previous()); }

    boolean running() { return running.get(); }

    boolean requestCleanup() {
        if (!settings.current().flag("cleanup") || !running.compareAndSet(false, true)) return false;
        try {
            cleanupScheduler.schedule(() -> runReserved("MANUAL"), Instant.now());
            return true;
        } catch (RuntimeException failure) {
            running.set(false);
            throw failure;
        }
    }

    private void automaticCleanup() {
        if (settings.current().flag("cleanup") && running.compareAndSet(false, true)) runReserved("AUTOMATIC");
    }

    private void runReserved(String trigger) {
        try {
            if (settings.current().flag("cleanup")) clean(trigger);
        } finally {
            running.set(false);
        }
    }

    // Telemetry must not prevent deletion of already-eligible records if its write fails.
    private void observe(Runnable action) {
        try { action.run(); }
        catch (RuntimeException failure) { LOG.warn("event=CLEANUP_TELEMETRY_FAILED",failure); }
    }

    private void clean(String trigger) {
        class Monitor implements RawCleanup.Observer {
            long id;
            boolean limited, paused;
            String error;
            void write(Runnable action) { if (id != 0) observe(action); }
            public void stage(String stage) { write(() -> executions.stage(id,stage)); }
            public void raw(int deleted,long scan,long boundary) { write(() -> executions.raw(id,deleted,scan,boundary)); }
            public void receipts(int deleted) { write(() -> executions.receipts(id,deleted)); }
            public void retry() { write(() -> executions.retry(id)); }
            public void failed(String stage) { error = "Falha na etapa " + stage + ". Consulte o log de indicadores."; }
            public void limited() { limited = true; }
            public void paused() { paused = true; }
        }
        var monitor = new Monitor();
        observe(() -> monitor.id=executions.begin(trigger));
        long count=0;
        try {
            cleanup.cleanup(monitor);
            if (settings.current().flag("cleanup") && !Thread.currentThread().isInterrupted()) {
                monitor.stage("HISTORY");
                int maxBatches=settings.current().number("cleanupCycleBatches");
                for (int batch=0; batch<maxBatches && settings.current().flag("cleanup") && !Thread.currentThread().isInterrupted(); batch++) {
                    var deleted=summaries.deleteMarkedHistoryDetail(settings.current().number("cleanupBatch"));
                    monitor.write(() -> executions.history(monitor.id,deleted.aggregate(),deleted.minute(),deleted.rollup()));
                    count+=deleted.total();
                    if (deleted.total()==0) break;
                    if (batch+1==maxBatches) monitor.limited();
                }
                LOG.info("event=HISTORY_RETENTION deleted={}",count);
            }
        } catch (RuntimeException failure) {
            monitor.error="Falha na limpeza. Consulte o log de indicadores.";
            LOG.error("event=CLEANUP_FAILED",failure);
        } finally {
            String status=monitor.error!=null ? "FAILED" : monitor.paused || !settings.current().flag("cleanup")
                || Thread.currentThread().isInterrupted() ? "STOPPED" : monitor.limited ? "LIMIT" : "COMPLETED";
            monitor.write(() -> executions.finish(monitor.id,status,monitor.error));
        }
    }

    private void schedule(AvailabilitySettings.Values old) {
        var v=settings.current();
        var now=Instant.now();
        if (old==null || old.number("cleanupMinutes")!=v.number("cleanupMinutes")) {
            if (clean!=null) clean.cancel(false);
            var delay=Duration.ofMinutes(v.number("cleanupMinutes"));
            clean=cleanupScheduler.scheduleWithFixedDelay(this::automaticCleanup,now.plus(delay),delay);
        }
    }
}
