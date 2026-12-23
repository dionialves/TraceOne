package br.com.scriptping.availability;

import br.com.scriptping.zabbix.Host;
import br.com.scriptping.IpAddress;
import br.com.scriptping.aggregation.MinuteAggregationService;
import br.com.scriptping.aggregation.MinuteAggregationService.Key;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.stereotype.Service;
import static br.com.scriptping.availability.AvailabilitySnapshot.*;
import static br.com.scriptping.availability.HostAvailabilityService.*;

/** Builds the published indicators and evaluates custom historical windows. */
@Service
public class PacketLossAnalysisService {
    private final MinuteAggregationService store;
    private final PacketLossPolicy policy;
    private final long aggregationInterval;
    long freshness() {
        return (aggregationInterval > 0 ? aggregationInterval : policy.current().number("aggregation"))
            + policy.current().seconds("tolerance");
    }
    int maxPoints() { return policy.current().number("points"); }
    @org.springframework.beans.factory.annotation.Autowired
    public PacketLossAnalysisService(MinuteAggregationService store, PacketLossPolicy policy) {
        this.store=store; this.policy=policy; this.aggregationInterval=0;
    }

    public PacketLossAnalysisService(MinuteAggregationService store, PacketLossPolicy policy,
        long aggregationInterval) {
        if (aggregationInterval<1) throw new IllegalArgumentException("Invalid aggregation interval");
        policy.validate();
        this.store=store; this.policy=policy; this.aggregationInterval=aggregationInterval;
    }

    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public AvailabilitySnapshot build(List<Host> hosts) {
        return buildAt(hosts, AvailabilityDashboard.MINUTES, System.currentTimeMillis());
    }

    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public AvailabilitySnapshot advance(List<Host> hosts, AvailabilitySnapshot previous) {
        return advanceAt(hosts, previous, System.currentTimeMillis());
    }

    AvailabilitySnapshot advanceAt(List<Host> hosts, AvailabilitySnapshot previous, long now) {
        hosts=hosts.stream().map(h -> new Host(h.id(),h.name(),h.ip(),List.copyOf(h.groups()),h.acknowledgedIcmpProblem())).toList();
        var log=org.slf4j.LoggerFactory.getLogger("routiva.indicators");
        var progress=store.progress();
        if (progress.processedAt()==null || progress.completeThrough()==0) return null;
        if (previous==null || previous.to()>progress.completeThrough()
            || previous.load().liveCursor()>progress.cursor()
            || !previous.periods().keySet().containsAll(AvailabilityDashboard.MINUTES)) {
            log.info("event=AVAILABILITY_REBUILD reason=missing_or_incompatible_checkpoint hosts={}",hosts.size());
            return buildAt(hosts,AvailabilityDashboard.MINUTES,now);
        }
        var changes=store.changesSince(previous.load().liveCursor(),progress.cursor());
        if (previous.load().liveCursor()<changes.floor() || changes.truncated()) {
            log.info("event=AVAILABILITY_REBUILD reason=journal_gap_or_replay_limit cursor={} floor={}",previous.load().liveCursor(),changes.floor());
            return buildAt(hosts,AvailabilityDashboard.MINUTES,now);
        }
        var old=new HashMap<String,Host>();
        previous.hosts().forEach(h -> old.put(h.id(),h));
        var added=hosts.stream().filter(h -> !old.containsKey(h.id()) || !Objects.equals(old.get(h.id()).ip(),h.ip())).toList();
        var seed=added.isEmpty()?null:buildAt(added,AvailabilityDashboard.MINUTES,now);
        var update=new AvailabilityIncrementalUpdate(store,hosts,changes.changes(),this::status,freshness(),policy);
        try {
            var next=update.apply(previous,seed,progress,now);
            log.info("event=AVAILABILITY_INCREMENTAL from_revision={} to_revision={} changes={} new_hosts={} range_reads={} reused_points={}",
                previous.load().liveCursor(),progress.cursor(),changes.changes().size(),added.size(),update.rangeReads(),update.reusedPoints());
            return next;
        } catch (AvailabilityIncrementalUpdate.InvalidState e) {
            log.warn("event=AVAILABILITY_REBUILD reason=inconsistent_counters");
            return buildAt(hosts,AvailabilityDashboard.MINUTES,now);
        }
    }

    AvailabilitySnapshot buildAt(List<Host> hosts, List<Integer> minutes, long now) {
        hosts = hosts.stream().map(h -> new Host(h.id(), h.name(), h.ip(), List.copyOf(h.groups()), h.acknowledgedIcmpProblem())).toList();
        var progress=store.progress();
        long reference=progress.completeThrough()>0 ? progress.completeThrough() : Math.floorDiv(now,60000)*60000;
        var earliest=store.earliestByHost(hosts);
        boolean accelerated=store.historyReady();
        // Live collection health is separate from the selected-period classification.
        var recent=store.totals(reference-policy.current().number("window")*60_000L, reference, hosts);
        String phase=progress.processedAt()==null ? "STARTING" : progress.cursor()<progress.boundary() ? "CATCHING_UP" : "COMPLETE";
        long retained=earliest.values().stream().mapToLong(Long::longValue).min().orElse(reference);
        var load=new IndicatorLoadStatus(phase, retained, progress.processedAt(), retained, progress.cursor(), progress.boundary());
        var periods=new HashMap<Integer, PeriodData>();
        for (int size : minutes) {
            var option=AvailabilityPeriod.of(size);
            long from=option.from(reference);
            var intervals=policy.split(option.intervals(from, reference));
            var observations=new HashMap<Key, Observation[]>();
            for (var bucket : store.historicalBuckets(intervals, hosts, accelerated)) {
                var s=bucket.summary();
                var points=observations.computeIfAbsent(s.key(), k -> {
                    var values=new Observation[intervals.size()];
                    Arrays.fill(values, Observation.EMPTY);
                    return values;
                });
                points[bucket.index()]=points[bucket.index()].plus(new Observation(s.healthy(), s.degraded(),
                    s.lost(), s.errors(), s.sum(), s.last(), bucket.validHostMinutes()));
            }
            var data=new HashMap<String, HostPeriod>();
            for (var host : hosts) {
                var key=new Key(host.id(), host.ip());
                var points=observations.get(key);
                if (points==null) { points=new Observation[intervals.size()]; Arrays.fill(points, Observation.EMPTY); }
                var total=Observation.EMPTY;
                for (var point : points) total=total.plus(point);
                var latest=recent.get(key);
                boolean fresh=latest!=null && now-latest.last()<=freshness();
                boolean healthy=fresh && latest.metrics().total()>0;
                var rating=policy.rate(Arrays.asList(points));
                data.put(host.id(), new HostPeriod(total, Arrays.asList(points), earliest.getOrDefault(key, reference),
                    status(host, total.metrics().rated(rating)), fresh, healthy, rating));
            }
            periods.put(size, new PeriodData(from, intervals, data));
        }
        return new AvailabilitySnapshot(AvailabilitySnapshot.FORMAT, UUID.randomUUID().toString(), now,
            reference, load, hosts, periods);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AvailabilityDashboard.View historical(List<Host> hosts, long from, long to, AvailabilityPeriod option) {
        return historical(hosts, from, to, option, null);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AvailabilityDashboard.View historical(List<Host> hosts, long from, long to, AvailabilityPeriod option,
        AvailabilityDashboard.GroupRows groups) {
        var intervals = policy.split(option.intervals(from, to));
        if (intervals.size() > maxPoints()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Selecione um agrupamento maior para este período");
        }
        var participants = hosts.stream().filter(h -> !h.acknowledgedIcmpProblem()).toList();
        var buckets = new Observation[intervals.size()];
        Arrays.fill(buckets, Observation.EMPTY);
        var totals = new HashMap<String, Observation>();
        var perHost = new HashMap<String,Map<Long,Observation>>();
        store.visitHistoricalBuckets(intervals, participants, store.historyReady(), bucket -> {
            var s = bucket.summary();
            var observation = new Observation(s.healthy(), s.degraded(), s.lost(), s.errors(),
                s.sum(), s.last(), bucket.validHostMinutes());
            perHost.computeIfAbsent(s.host(), k -> new HashMap<>()).merge(policy.version(s.last()),observation,Observation::plus);
            totals.merge(s.host(), observation, Observation::plus);
            buckets[bucket.index()] = buckets[bucket.index()].plus(observation);
        });
        var total = Observation.EMPTY;
        var series = new ArrayList<Point>();
        for (int i = 0; i < buckets.length; i++) {
            var interval = intervals.get(i);
            total = total.plus(buckets[i]);
            series.add(new Point(interval.from(), interval.from(), interval.to(), interval.partial(),
                false, buckets[i].metrics()));
        }
        var rows = hosts.stream().map(host -> {
            var observation = totals.getOrDefault(host.id(), Observation.EMPTY);
            var metrics = observation.metrics().rated(policy.rate(perHost.getOrDefault(host.id(),Map.of()),Map.of()));
            String status = host.acknowledgedIcmpProblem() ? "RECONHECIDO" : status(host, metrics);
            if (groups != null) groups.add(host, observation, status);
            return new AvailabilityDashboard.Row(host.id(), host.name(), metrics, host.ip(), host.groups(), status,
                metrics.total() > 0, metrics.total() > 0);
        }).toList();
        long observed = participants.isEmpty() ? 0 : total.validMinutes() * 60_000L / participants.size();
        var report = new Report(from, to, option.bucketMinutes() * 60_000L, total.metrics().rated(policy.rate(Arrays.asList(buckets))),
            List.copyOf(series), "", System.currentTimeMillis(), total.lastSampleAt(),
            store.earliest(participants, to), null, option.grouping(), observed);
        return new AvailabilityDashboard.View(report, rows);
    }

    private String status(Host host, Metrics metrics) {
        if (!IpAddress.isValid(host.ip())) return "SEM_IP";
        if (metrics.total()==0) return metrics.errors()>0 ? "FALHA_COLETA" : "SEM_DADOS";
        var rating=metrics.rating();
        return switch (PacketLossPolicy.worst(rating.latency(),rating.loss())) {
            case "CRITICO" -> "CRITICO";
            case "ATENCAO" -> "DEGRADADO";
            default -> "NORMAL";
        };
    }

    AvailabilityDashboard.View viewAt(List<Host> hosts, int minutes, long now) {
        return buildAt(hosts, List.of(minutes), now).view(minutes, hosts);
    }
}
