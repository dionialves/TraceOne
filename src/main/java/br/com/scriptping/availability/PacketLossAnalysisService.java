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
import static br.com.scriptping.availability.AvailabilityCalculation.*;
import static br.com.scriptping.availability.HostAvailabilityService.*;

/** Computes the requested indicators from a consistent read of the retained history. */
@Service
public class PacketLossAnalysisService {
    private final MinuteAggregationService store;
    private final PacketLossPolicy policy;
    private final long aggregationInterval;
    private final HistoricalIndicatorReader historicalIndicators;
    long freshness() {
        return (aggregationInterval > 0 ? aggregationInterval : policy.current().number("aggregation"))
            + policy.current().seconds("tolerance");
    }
    int maxPoints() { return policy.current().number("points"); }
    public PacketLossAnalysisService(MinuteAggregationService store, PacketLossPolicy policy) {
        this(store, policy, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PacketLossAnalysisService(MinuteAggregationService store, PacketLossPolicy policy,
        HistoricalIndicatorReader historicalIndicators) {
        this.store=store; this.policy=policy; this.aggregationInterval=0;
        this.historicalIndicators=historicalIndicators;
    }

    public PacketLossAnalysisService(MinuteAggregationService store, PacketLossPolicy policy,
        long aggregationInterval) {
        if (aggregationInterval<1) throw new IllegalArgumentException("Invalid aggregation interval");
        policy.validate();
        this.store=store; this.policy=policy; this.aggregationInterval=aggregationInterval;
        this.historicalIndicators=null;
    }

    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public AvailabilityCalculation calculate(List<Host> hosts, int minutes) {
        if (store.progress().completeThrough()==0) return null;
        return buildAt(hosts, List.of(minutes), System.currentTimeMillis());
    }

    long completeThrough() { return store.progress().completeThrough(); }

    AvailabilityCalculation buildAt(List<Host> hosts, List<Integer> minutes, long now) {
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
            var intervals=store.availableIntervals(policy.split(option.intervals(from, reference)));
            if (!intervals.isEmpty()) from=intervals.getFirst().from();
            var observations=new HashMap<Key, Observation[]>();
            store.visitHistoricalBuckets(intervals, hosts, accelerated, bucket -> {
                var s=bucket.summary();
                var points=observations.computeIfAbsent(s.key(), k -> {
                    var values=new Observation[intervals.size()];
                    Arrays.fill(values, Observation.EMPTY);
                    return values;
                });
                points[bucket.index()]=points[bucket.index()].plus(new Observation(s.healthy(), s.degraded(),
                    s.lost(), s.errors(), s.sum(), s.last(), bucket.validHostMinutes()));
            });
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
        return new AvailabilityCalculation(AvailabilityCalculation.FORMAT, UUID.randomUUID().toString(), now,
            reference, load, hosts, periods);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 10)
    public AvailabilityDashboard.View historical(List<Host> hosts, long from, long to, AvailabilityPeriod option) {
        return historical(hosts, from, to, option, null);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 10)
    public AvailabilityDashboard.View historical(List<Host> hosts, long from, long to, AvailabilityPeriod option,
        AvailabilityDashboard.GroupRows groups) {
        var intervals = store.availableIntervals(policy.split(option.intervals(from, to)));
        if (intervals.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "O intervalo não contém um bloco histórico completo. Amplie o período.");
        from=intervals.getFirst().from(); to=intervals.getLast().to();
        if (intervals.size() > maxPoints()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Selecione um agrupamento maior para este período");
        }
        var participants = hosts.stream().filter(h -> !h.acknowledgedIcmpProblem()).toList();
        var buckets = new Observation[intervals.size()];
        Arrays.fill(buckets, Observation.EMPTY);
        var totals = new HashMap<String, Observation>();
        var perHost = new HashMap<String,Map<Long,Observation>>();
        java.util.function.Consumer<MinuteAggregationService.HistoricalBucket> consume = bucket -> {
            var s = bucket.summary();
            var observation = new Observation(s.healthy(), s.degraded(), s.lost(), s.errors(),
                s.sum(), s.last(), bucket.validHostMinutes());
            perHost.computeIfAbsent(s.host(), k -> new HashMap<>()).merge(policy.version(s.last()),observation,Observation::plus);
            totals.merge(s.host(), observation, Observation::plus);
            buckets[bucket.index()] = buckets[bucket.index()].plus(observation);
        };
        if (historicalIndicators == null) store.visitHistoricalBuckets(intervals, participants, store.historyReady(), consume);
        else historicalIndicators.visit(intervals, participants, consume);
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
            store.earliest(participants, to), null, grouping(option,intervals), observed);
        return new AvailabilityDashboard.View(report, rows);
    }

    static String grouping(AvailabilityPeriod option,List<AvailabilityPeriod.Interval> intervals) {
        if (option.bucketMinutes()>0 && intervals.stream().anyMatch(i -> i.to()-i.from()>option.bucketMinutes()*60_000L))
            return "Variável (resolução histórica)";
        return option.grouping();
    }

    static String status(Host host, Metrics metrics) {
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
