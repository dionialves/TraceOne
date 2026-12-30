package br.com.scriptping.availability;

import br.com.scriptping.zabbix.Host;
import java.util.*;
import static br.com.scriptping.availability.HostAvailabilityService.*;

/** Request-local calculation; never cached or persisted. Raw sums preserve weighting. */
public record AvailabilityCalculation(int format, String version, long builtAt, long to,
    IndicatorLoadStatus load, List<Host> hosts, Map<Integer, PeriodData> periods, Set<String> activeHostIds) {
    public static final int FORMAT = 3;

    public AvailabilityCalculation {
        activeHostIds = activeHostIds == null ? hosts.stream().map(Host::id).collect(java.util.stream.Collectors.toUnmodifiableSet()) : Set.copyOf(activeHostIds);
        hosts = List.copyOf(hosts);
        periods = Map.copyOf(periods);
    }

    public AvailabilityCalculation(int format, String version, long builtAt, long to,
        IndicatorLoadStatus load, List<Host> hosts, Map<Integer, PeriodData> periods) {
        this(format, version, builtAt, to, load, hosts, periods, null);
    }

    public record Observation(long healthy, long degraded, long lost, long errors,
        double latencySum, Long lastSampleAt, long validMinutes) {
        static final Observation EMPTY = new Observation(0, 0, 0, 0, 0, null, 0);
        Observation plus(Observation b) {
            if (b.lastSampleAt == null) return this;
            if (lastSampleAt == null) return b;
            Long last = Math.max(lastSampleAt, b.lastSampleAt);
            return new Observation(healthy+b.healthy, degraded+b.degraded, lost+b.lost,
                errors+b.errors, latencySum+b.latencySum, last, validMinutes+b.validMinutes);
        }
        Metrics metrics() {
            var c = new Counts();
            c.h=healthy; c.d=degraded; c.p=lost; c.e=errors; c.sum=latencySum;
            return c.metrics();
        }
    }

    public record HostPeriod(Observation total, List<Observation> points, long retainedFrom,
        String status, boolean fresh, boolean collectorHealthy, PacketLossPolicy.Rating rating) {
        public HostPeriod(Observation total,List<Observation> points,long retainedFrom,String status,boolean fresh,boolean collectorHealthy) {
            this(total,points,retainedFrom,status,fresh,collectorHealthy,null);
        }
        public HostPeriod { points = List.copyOf(points); }
    }

    public record PeriodData(long from, List<AvailabilityPeriod.Interval> intervals,
        Map<String, HostPeriod> hosts, List<Observation> combined) {
        public PeriodData(long from, List<AvailabilityPeriod.Interval> intervals, Map<String,HostPeriod> hosts) {
            this(from, intervals, hosts, null);
        }
        public PeriodData {
            intervals = List.copyOf(intervals);
            hosts = Map.copyOf(hosts);
        }
    }

    AvailabilityDashboard.View view(int minutes, List<Host> selection) {
        return view(minutes,selection,null);
    }

    AvailabilityDashboard.View view(int minutes,List<Host> selection,PacketLossPolicy policy) {
        var period = periods.get(minutes);
        if (period == null) throw new IllegalArgumentException("Período inválido");
        var total = Observation.EMPTY;
        var points = new Observation[period.intervals.size()];
        if (period.combined == null) Arrays.fill(points, Observation.EMPTY);
        else points = period.combined.toArray(Observation[]::new);
        var rows = new ArrayList<AvailabilityDashboard.Row>();
        long retainedFrom = to;
        int participants = 0;
        for (var host : selection) {
            var data = period.hosts.get(host.id());
            if (host.acknowledgedIcmpProblem()) {
                if (activeHostIds.contains(host.id())) rows.add(new AvailabilityDashboard.Row(host.id(), host.name(),
                    Observation.EMPTY.metrics(), host.ip(), host.groups(), "RECONHECIDO", false, false));
                continue;
            }
            participants++;
            total = total.plus(data.total);
            retainedFrom = Math.min(retainedFrom, data.retainedFrom);
            if (period.combined == null) for (int i=0; i<points.length; i++) points[i] = points[i].plus(data.points.get(i));
            if (activeHostIds.contains(host.id())) rows.add(new AvailabilityDashboard.Row(host.id(), host.name(), data.total.metrics().rated(data.rating()),
                host.ip(), host.groups(), data.status, data.fresh, data.collectorHealthy));
        }
        var series = new ArrayList<Point>();
        for (int i=0; i<points.length; i++) {
            var interval = period.intervals.get(i);
            series.add(new Point(interval.from(), interval.from(), interval.to(), interval.partial(), false, points[i].metrics()));
        }
        var option = AvailabilityPeriod.of(minutes);
        long observed = participants == 0 ? 0 : total.validMinutes*60_000L/participants;
        var report = new Report(period.from, to, option.bucketMinutes()*60_000L, policy==null ? total.metrics() : total.metrics().rated(policy.rate(Arrays.asList(points))),
            List.copyOf(series), version+":"+minutes+":"+selection.stream().map(Host::id).sorted().toList(),
            load.evaluatedAt(), total.lastSampleAt, retainedFrom, load, PacketLossAnalysisService.grouping(option,period.intervals()), observed);
        return new AvailabilityDashboard.View(report, List.copyOf(rows));
    }
}
