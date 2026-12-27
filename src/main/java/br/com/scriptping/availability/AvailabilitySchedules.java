package br.com.scriptping.availability;

import br.com.scriptping.aggregation.MinuteAggregationService;
import br.com.scriptping.cleanup.RawCleanup;
import java.time.*;
import java.util.concurrent.ScheduledFuture;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

@Component
class AvailabilitySchedules {
    private final AvailabilitySettings settings;
    private final TaskScheduler cleanupScheduler;
    private final RawCleanup cleanup;
    private final MinuteAggregationService summaries;
    private ScheduledFuture<?> clean;

    AvailabilitySchedules(AvailabilitySettings settings, @org.springframework.beans.factory.annotation.Qualifier("cleanupScheduler") TaskScheduler cleanupScheduler, RawCleanup cleanup, MinuteAggregationService summaries) {
        this.settings=settings;
        this.cleanupScheduler=cleanupScheduler;
        this.cleanup=cleanup;
        this.summaries=summaries;
    }

    @jakarta.annotation.PostConstruct
    void start() { schedule(null); }

    @EventListener
    synchronized void changed(AvailabilitySettings.Changed event) { schedule(event.previous()); }

    private void clean() {
        cleanup.cleanup();
        if (!settings.current().flag("cleanup")) return;
        long count=0;
        // Bound each transaction, not the amount of history that can be cleaned per cycle.
        while (settings.current().flag("cleanup") && !Thread.currentThread().isInterrupted()) {
            int deleted=summaries.deleteMarkedHistory(settings.current().number("cleanupBatch"));
            count+=deleted;
            if (deleted==0) break;
        }
        org.slf4j.LoggerFactory.getLogger("routiva.indicators").info("event=HISTORY_RETENTION deleted={}",count);
    }

    private void schedule(AvailabilitySettings.Values old) {
        var v=settings.current();
        var now=Instant.now();
        if (old==null || old.number("cleanupHours")!=v.number("cleanupHours")) {
            if (clean!=null) clean.cancel(false);
            var delay=Duration.ofHours(v.number("cleanupHours"));
            clean=cleanupScheduler.scheduleWithFixedDelay(this::clean,now.plus(delay),delay);
        }
    }
}
