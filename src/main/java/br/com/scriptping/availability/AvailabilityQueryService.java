package br.com.scriptping.availability;

import br.com.scriptping.zabbix.Host;
import br.com.scriptping.zabbix.ZabbixService;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Standard windows use published counters. Explicit ranges use retained history. */
@Service
public class AvailabilityQueryService {
    private final PacketLossAnalysisService builder;
    private final ZabbixService monitor;
    private final PacketLossPolicy policy;
    private final IndicatorReader indicators;
    private final java.util.concurrent.Semaphore standardSlots = new java.util.concurrent.Semaphore(2);
    private final java.util.concurrent.Semaphore historicalSlot = new java.util.concurrent.Semaphore(1);

    public AvailabilityQueryService(PacketLossAnalysisService builder, ZabbixService monitor,
                                    PacketLossPolicy policy, IndicatorReader indicators) {
        this.builder=builder; this.monitor=monitor; this.policy=policy; this.indicators=indicators;
    }

    private List<Host> catalogue(List<Host> active) {
        var catalogue = new LinkedHashMap<String, Host>();
        monitor.historicalHosts().forEach(h -> catalogue.put(h.id(), h));
        active.forEach(h -> catalogue.put(h.id(), h));
        var disabled=monitor.availabilityDisabledIds();
        return catalogue.values().stream().filter(h -> !disabled.contains(h.id())).toList();
    }

    private AvailabilityCalculation calculate(int minutes, List<Host> selected, List<Host> active) {
        return calculate(minutes,selected,active,true);
    }

    private AvailabilityCalculation calculate(int minutes,List<Host> selected,List<Host> active,boolean graph) {
        if (!standardSlots.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
            "Há consultas em andamento. Tente novamente em instantes.");
        AvailabilityCalculation data;
        try {
            data=indicators.read(selected,minutes,graph);
        } finally {
            standardSlots.release();
        }
        if (data==null) return null;
        return new AvailabilityCalculation(data.format(),data.version(),data.builtAt(),data.to(),data.load(),
            data.hosts(),data.periods(),active.stream().map(Host::id).collect(java.util.stream.Collectors.toSet()));
    }

    private static List<Host.Group> groups(List<Host> hosts) {
        return hosts.stream().flatMap(h -> h.groups().stream()).distinct()
            .sorted(Comparator.comparing(Host.Group::name,String.CASE_INSENSITIVE_ORDER)).toList();
    }

    public AvailabilityDashboard.Result query(int minutes, String groupId) {
        return query(minutes, groupId, false);
    }

    AvailabilityDashboard.Result query(int minutes, String groupId, boolean groupTable) {
        if (!AvailabilityDashboard.MINUTES.contains(minutes))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Período inválido");
        var active=List.copyOf(monitor.hosts());
        var catalogue=catalogue(active);
        var allGroups=groups(catalogue);
        var groupIds = java.util.Arrays.stream(groupId.split(",")).filter(id -> !id.isEmpty()).collect(java.util.stream.Collectors.toSet());
        if (groupIds.stream().anyMatch(id -> !id.equals("__none__") && allGroups.stream().noneMatch(g -> g.id().equals(id))))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Grupo indisponível");
        var selected=groupId.isEmpty() ? catalogue : catalogue.stream()
            .filter(h -> h.groups().stream().anyMatch(g -> groupIds.contains(g.id()))).toList();
        var calculation=calculate(minutes, selected, active);
        if (calculation==null) return new AvailabilityDashboard.Result(allGroups, null);
        var view=calculation.view(minutes, selected, policy);
        if (!groupTable) return new AvailabilityDashboard.Result(allGroups, view);
        var groups = new AvailabilityDashboard.GroupRows();
        var period = calculation.periods().get(minutes);
        for (var host : calculation.hosts()) {
            if (!groupId.isEmpty() && host.groups().stream().noneMatch(g -> groupIds.contains(g.id()))) continue;
            var hostPeriod = period.hosts().get(host.id());
            groups.add(host, hostPeriod.total(), hostPeriod.status());
        }
        return new AvailabilityDashboard.Result(allGroups, view, groups.rows());
    }

    AvailabilityDashboard.Result historical(int minutes, String groupId, Long from, Long to, Integer bucket,
        boolean groupTable) {
        var active=List.copyOf(monitor.hosts());
        var catalogue=catalogue(active);
        var allGroups=groups(catalogue);
        if (builder.completeThrough()==0) return new AvailabilityDashboard.Result(allGroups,null);
        var ids = new HashSet<>(Arrays.asList(groupId.split(",")));
        if (ids.stream().anyMatch(id -> !id.isEmpty() && !id.equals("__none__")
            && allGroups.stream().noneMatch(g -> g.id().equals(id)))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Grupo indisponível");
        }
        var hosts = catalogue.stream().filter(h -> groupId.isEmpty()
            || h.groups().stream().anyMatch(g -> ids.contains(g.id()))).toList();
        return historicalView(active, allGroups, hosts, minutes, from, to, bucket, groupTable);
    }

    AvailabilityDashboard.HostView hostView(int minutes, String hostId, Long from, Long to, Integer bucket) {
        var active=List.copyOf(monitor.hosts());
        var catalogue=catalogue(active);
        if (builder.completeThrough()==0) return null;
        var host=findHost(catalogue,hostId);
        var hosts=List.of(host);
        if (from == null && bucket == null) {
            var result=calculate(minutes,hosts,active);
            return result==null ? null : new AvailabilityDashboard.HostView(host.name(),result.view(minutes,hosts,policy));
        }
        var view = historicalView(active, groups(catalogue), hosts, minutes, from, to, bucket, false).view();
        return new AvailabilityDashboard.HostView(host.name(),view);
    }

    private AvailabilityDashboard.Result historicalView(List<Host> active, List<Host.Group> allGroups, List<Host> hosts,
        int minutes, Long from, Long to, Integer bucket, boolean groupTable) {
        long end = to == null ? builder.completeThrough() : Math.min(to,builder.completeThrough());
        long start = from == null ? AvailabilityPeriod.of(minutes).from(end) : from;
        if (start>=end) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Período ainda não consolidado");
        int duration = (int) ((end - start) / 60_000);
        int automatic = AvailabilityPeriod.OPTIONS.stream().filter(p -> p.minutes() >= duration)
            .findFirst().orElse(AvailabilityPeriod.of(1051200)).bucketMinutes();
        int grouping = bucket == null ? automatic : bucket;
        if (grouping > 0 && duration / grouping > builder.maxPoints()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Selecione um agrupamento maior para este período");
        }
        var option = new AvailabilityPeriod(duration, "", grouping, 0);
        var groups = groupTable ? new AvailabilityDashboard.GroupRows() : null;
        if (!historicalSlot.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
            "Já existe uma consulta histórica em andamento. Tente novamente em instantes.");
        AvailabilityDashboard.View view;
        try {
            view = groupTable ? builder.historical(hosts, start, end, option, groups)
                : builder.historical(hosts, start, end, option);
        } finally {
            historicalSlot.release();
        }
        var activeIds = active.stream().map(Host::id).collect(java.util.stream.Collectors.toSet());
        var activeRows = view.hosts().stream().filter(row -> activeIds.contains(row.id())).toList();
        return new AvailabilityDashboard.Result(allGroups, new AvailabilityDashboard.View(view.report(), activeRows),
            groups == null ? List.of() : groups.rows());
    }

    public record GroupTotal(String id, String name, int hosts, HostAvailabilityService.Metrics metrics,
        long observedMillis, String status) {}
    public record GroupTotals(long from, long to, String version, List<GroupTotal> groups) {}

    /** Calculate the requested period and combine group memberships. */
    public GroupTotals groupTotals(int minutes, List<Host> inventory) {
        AvailabilityPeriod.of(minutes);
        var calculation = calculate(minutes,catalogue(inventory),inventory,false);
        var period = calculation == null ? null : calculation.periods().get(minutes);
        class Aggregate {
            String name;
            int hosts, participants, severity;
            AvailabilityCalculation.Observation total = AvailabilityCalculation.Observation.EMPTY;
        }
        var targets = new HashMap<String, String>();
        if (calculation != null) calculation.hosts().forEach(h -> targets.put(h.id(), h.ip()));
        var totals = new LinkedHashMap<String, Aggregate>();
        var activeIds = inventory.stream().map(Host::id).collect(java.util.stream.Collectors.toSet());
        var catalogue = new LinkedHashMap<String, Host>();
        if (calculation != null) calculation.hosts().stream()
            .filter(h -> !calculation.activeHostIds().contains(h.id()))
            .forEach(h -> catalogue.put(h.id(), h));
        inventory.stream().filter(h -> !monitor.availabilityDisabledIds().contains(h.id())).forEach(h -> catalogue.put(h.id(), h));
        for (var host : catalogue.values()) {
            var data = period == null ? null : period.hosts().get(host.id());
            // Never attach measurements from a previous inventory target to a changed IP.
            boolean sameTarget = targets.containsKey(host.id()) && Objects.equals(targets.get(host.id()), host.ip());
            for (var group : new HashSet<>(host.groups())) {
                var aggregate = totals.computeIfAbsent(group.id(), key -> new Aggregate());
                aggregate.name = group.name();
                if (host.acknowledgedIcmpProblem()) continue;
                if (activeIds.contains(host.id())) aggregate.hosts++;
                aggregate.participants++;
                if (data != null && sameTarget) {
                    aggregate.total = aggregate.total.plus(data.total());
                    aggregate.severity = Math.max(aggregate.severity,
                        "CRITICO".equals(data.status()) ? 2 : "DEGRADADO".equals(data.status()) ? 1 : 0);
                }
            }
        }
        var rows = new ArrayList<GroupTotal>();
        totals.forEach((id, a) -> rows.add(new GroupTotal(id, a.name, a.hosts, a.total.metrics(),
            a.participants == 0 ? 0 : a.total.validMinutes() * 60_000L / a.participants,
            a.total.metrics().total() == 0 ? "SEM_DADOS" : a.severity == 2 ? "CRITICO" : a.severity == 1 ? "DEGRADADO" : "NORMAL")));
        return new GroupTotals(period == null ? 0 : period.from(), calculation == null ? 0 : calculation.to(),
            calculation == null ? "" : calculation.version(), List.copyOf(rows));
    }

    public record MapMetric(String type, String id, HostAvailabilityService.Metrics metrics,
        Long lastSampleAt, Double availability) {
        public MapMetric(String type, String id, HostAvailabilityService.Metrics metrics) {
            this(type, id, metrics, null, metrics.operational());
        }
    }
    public record MapMetrics(long from, long to, String version, long builtAt, List<MapMetric> elements) {}

    /** Calculate only the period and hosts requested by the map. */
    public MapMetrics mapMetrics(int minutes, Set<String> groups, Set<String> hosts, List<Host> inventory) {
        AvailabilityPeriod.of(minutes);
        var selected=catalogue(inventory).stream().filter(h -> hosts.contains(h.id()) || h.groups().stream().anyMatch(g -> groups.contains(g.id()))).toList();
        var calculation = calculate(minutes,selected,inventory,false);
        if (calculation == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Carregando indicadores");
        var period = calculation.periods().get(minutes);
        if (period == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Período inválido");
        var totals = new LinkedHashMap<String, AvailabilityCalculation.Observation>();
        groups.forEach(id -> totals.put("group:" + id, AvailabilityCalculation.Observation.EMPTY));
        hosts.forEach(id -> totals.put("host:" + id, AvailabilityCalculation.Observation.EMPTY));
        var parts = new HashMap<String,Map<Long,AvailabilityCalculation.Observation>>();
        var averages = new HashMap<String,Map<Long,DoubleSummaryStatistics>>();
        var groupAvailability = new HashMap<String, DoubleSummaryStatistics>();
        var targets = new HashMap<String, Host>();
        calculation.hosts().forEach(h -> targets.put(h.id(), h));
        var catalogue = new LinkedHashMap<String, Host>();
        calculation.hosts().stream().filter(h -> !calculation.activeHostIds().contains(h.id()))
            .forEach(h -> catalogue.put(h.id(), h));
        inventory.stream().filter(h -> !monitor.availabilityDisabledIds().contains(h.id())).forEach(h -> catalogue.put(h.id(), h));
        for (var host : catalogue.values()) {
            var previous = targets.get(host.id());
            var data = period.hosts().get(host.id());
            if (data == null || previous == null || !Objects.equals(previous.ip(), host.ip())
                || host.acknowledgedIcmpProblem()) continue;
            if (!hosts.contains(host.id()) && host.groups().stream().noneMatch(g -> groups.contains(g.id()))) continue;
            if (hosts.contains(host.id())) totals.put("host:" + host.id(), data.total());
            var segments = policy == null ? Map.<Long,AvailabilityCalculation.Observation>of() : policy.segments(data.points());
            parts.put("host:" + host.id(),segments);
            Double availability = data.total().metrics().operational();
            host.groups().stream().map(Host.Group::id).distinct().filter(groups::contains).forEach(id -> {
                String key = "group:" + id;
                segments.forEach((version,obs) -> {
                    parts.computeIfAbsent(key,k -> new HashMap<>()).merge(version,obs,AvailabilityCalculation.Observation::plus);
                    if (obs.metrics().operational()!=null) averages.computeIfAbsent(key,k -> new HashMap<>())
                        .computeIfAbsent(version,k -> new DoubleSummaryStatistics()).accept(obs.metrics().operational());
                });
                totals.compute(key, (groupKey, total) -> total.plus(data.total()));
                if (availability != null) {
                    groupAvailability.computeIfAbsent(key, groupKey -> new DoubleSummaryStatistics()).accept(availability);
                }
            });
        }
        var elements = totals.entrySet().stream().map(e -> {
            int separator = e.getKey().indexOf(':');
            String type = e.getKey().substring(0, separator);
            var metrics = e.getValue().metrics();
            Double availability = metrics.operational();
            if (type.equals("group")) {
                var statistics = groupAvailability.get(e.getKey());
                availability = statistics == null ? null : statistics.getAverage();
            }
            if (policy!=null) metrics=metrics.rated(policy.rate(parts.getOrDefault(e.getKey(),Map.of()),
                averages.getOrDefault(e.getKey(),Map.of())));
            return new MapMetric(type, e.getKey().substring(separator + 1), metrics,
                e.getValue().lastSampleAt(), availability);
        }).toList();
        return new MapMetrics(period.from(), calculation.to(), calculation.version(),
            calculation.load()!=null && calculation.load().evaluatedAt()!=null ? calculation.load().evaluatedAt() : calculation.builtAt(), elements);
    }

    public HostAvailabilityService.Report host(String id, int minutes) {
        var active=List.copyOf(monitor.hosts());
        var host=findHost(catalogue(active),id);
        var calculation=calculate(minutes,List.of(host),active);
        if (calculation==null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Aguardando agregação");
        return calculation.view(minutes,List.of(host),policy).report();
    }

    private Host findHost(List<Host> catalogue, String id) {
        return catalogue.stream().filter(h -> h.id().equals(id)).findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Host indisponível"));
    }
}
