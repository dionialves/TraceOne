package br.com.scriptping.availability;

import br.com.scriptping.aggregation.MinuteAggregationScheduled;
import br.com.scriptping.cleanup.RawCleanup;
import java.time.*;
import java.util.concurrent.ScheduledFuture;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

@Component
class AvailabilitySchedules {
    private final AvailabilitySettings settings;
    private final TaskScheduler indicatorScheduler, availabilityScheduler, cleanupScheduler;
    private final MinuteAggregationScheduled aggregation;
    private final AvailabilitySnapshotCache publisher;
    private final RawCleanup cleanup;
    private ScheduledFuture<?> aggregate, publish, clean;

    AvailabilitySchedules(AvailabilitySettings settings, TaskScheduler indicatorScheduler,
        TaskScheduler availabilityScheduler, TaskScheduler cleanupScheduler,
        MinuteAggregationScheduled aggregation, AvailabilitySnapshotCache publisher, RawCleanup cleanup) {
        this.settings=settings;
        this.indicatorScheduler=indicatorScheduler;
        this.availabilityScheduler=availabilityScheduler;
        this.cleanupScheduler=cleanupScheduler;
        this.aggregation=aggregation;
        this.publisher=publisher;
        this.cleanup=cleanup;
    }

    @jakarta.annotation.PostConstruct
    void start() { schedule(null); }

    @EventListener
    synchronized void changed(AvailabilitySettings.Changed event) { schedule(event.previous()); }

    private void schedule(AvailabilitySettings.Values old) {
        var v=settings.current();
        var now=Instant.now();
        if (old==null || old.number("aggregation")!=v.number("aggregation")) {
            if (aggregate!=null) aggregate.cancel(false);
            aggregate=indicatorScheduler.scheduleAtFixedRate(aggregation::aggregate,
                now.plusMillis(old==null ? v.number("aggregationDelay") : v.number("aggregation")),
                Duration.ofMillis(v.number("aggregation")));
        }
        if (old==null || old.number("publication")!=v.number("publication")) {
            if (publish!=null) publish.cancel(false);
            publish=availabilityScheduler.scheduleWithFixedDelay(publisher::refresh,
                now.plusMillis(old==null ? v.number("publicationDelay") : v.number("publication")),
                Duration.ofMillis(v.number("publication")));
        }
        if (old==null || old.number("cleanupHours")!=v.number("cleanupHours")) {
            if (clean!=null) clean.cancel(false);
            var delay=Duration.ofHours(v.number("cleanupHours"));
            clean=cleanupScheduler.scheduleWithFixedDelay(cleanup::cleanup,now.plus(delay),delay);
        }
    }
}
