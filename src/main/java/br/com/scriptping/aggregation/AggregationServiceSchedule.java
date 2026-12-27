package br.com.scriptping.aggregation;

import br.com.scriptping.availability.AvailabilitySettings;
import jakarta.annotation.PostConstruct;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ScheduledFuture;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

/** Dedicated lifecycle of the aggregation service; cleanup remains independent. */
@Component
class AggregationServiceSchedule {
    private final AvailabilitySettings settings;
    private final TaskScheduler scheduler;
    private final MinuteAggregationScheduled aggregation;
    private ScheduledFuture<?> future;

    AggregationServiceSchedule(AvailabilitySettings settings, @Qualifier("indicatorScheduler") TaskScheduler scheduler,
                               MinuteAggregationScheduled aggregation) {
        this.settings = settings;
        this.scheduler = scheduler;
        this.aggregation = aggregation;
    }

    @PostConstruct
    void start() { schedule(null); }

    @EventListener
    synchronized void changed(AvailabilitySettings.Changed event) { schedule(event.previous()); }

    private void schedule(AvailabilitySettings.Values previous) {
        var current = settings.current();
        if (previous != null && previous.flag("aggregationEnabled") == current.flag("aggregationEnabled")
            && previous.number("aggregation") == current.number("aggregation")) return;
        if (future != null) future.cancel(false);
        future = null;
        if (current.flag("aggregationEnabled")) {
            long delay = previous == null ? current.number("aggregationDelay")
                : previous.flag("aggregationEnabled") ? current.number("aggregation") : 0;
            future = scheduler.scheduleAtFixedRate(aggregation::aggregate, Instant.now().plusMillis(delay),
                Duration.ofMillis(current.number("aggregation")));
        }
    }
}
