package br.com.scriptping.aggregation;

import br.com.scriptping.availability.AvailabilitySettings;
import com.zaxxer.hikari.HikariDataSource;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** One dispatcher, three independent deadlines. Never queue missed ticks behind a long cycle. */
@Component
class AggregationServiceSchedule {
    private final AvailabilitySettings settings;
    private final MinuteAggregationScheduled aggregation;
    private final DataSource source;
    private final Map<Integer,Long> next = new HashMap<>();

    AggregationServiceSchedule(AvailabilitySettings settings,MinuteAggregationScheduled aggregation,DataSource source) {
        this.settings=settings;
        this.aggregation=aggregation;
        this.source=source;
        reset(null,System.currentTimeMillis());
    }

    @EventListener
    void changed(AvailabilitySettings.Changed event) {
        reset(event.previous(),System.currentTimeMillis());
    }

    synchronized void reset(AvailabilitySettings.Values previous,long now) {
        for (int m:AggregationResolution.MINUTES) {
            var cycle=AggregationCycle.of(settings.current(),m);
            if (previous!=null && cycle.equals(AggregationCycle.of(previous,m))) continue;
            if (!cycle.active()) next.remove(m);
            else next.put(m,now+(previous==null?cycle.delayMs():0));
        }
    }

    synchronized Long nextAt(int m) { return next.get(m); }

    synchronized int due(long now) {
        for (int m:AggregationResolution.MINUTES)
            if (next.getOrDefault(m,Long.MAX_VALUE)<=now) return m;
        return 0;
    }

    private String suspension(int m) {
        if (m==1) return null;
        int waiting=due(System.currentTimeMillis());
        if (waiting>0 && waiting<m) return "PRIORITY";
        if (source instanceof HikariDataSource pool && pool.getHikariPoolMXBean()!=null) {
            var metrics=pool.getHikariPoolMXBean();
            if (metrics.getThreadsAwaitingConnection()>0 || metrics.getActiveConnections()*100L>=
                (long)settings.number("cyclePool")*pool.getMaximumPoolSize()) return "OVERLOAD";
        }
        return null;
    }

    @Scheduled(scheduler="indicatorScheduler",fixedDelay=250)
    void dispatch() {
        long now=System.currentTimeMillis();
        int m=due(now);
        if (m==0) return;
        var cycle=AggregationCycle.of(settings.current(),m);
        if (!cycle.active()) return;
        synchronized (this) { next.put(m,now+cycle.intervalMs()); }
        String status=aggregation.run(cycle,()->suspension(m));
        synchronized (this) {
            if (!next.containsKey(m)) return;
            if ("PRIORITY".equals(status)) next.put(m,System.currentTimeMillis());
            else if ("OVERLOAD".equals(status) || "BACKLOG".equals(status))
                next.put(m,Math.min(next.get(m),System.currentTimeMillis()+15000));
        }
    }
}
