package br.com.scriptping.availability;

import br.com.scriptping.zabbix.Host;
import br.com.scriptping.zabbix.ZabbixService;
import jakarta.annotation.PostConstruct;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Relative dashboard reads use a published generation. Custom history uses its inventory. */
@Service
public class AvailabilitySnapshotCache {
    private static final Logger LOG=LoggerFactory.getLogger("routiva.indicators");
    private final PacketLossAnalysisService builder;
    private final AvailabilitySnapshotRepository repository;
    private final ZabbixService monitor;
    private volatile Generation current;
    @org.springframework.beans.factory.annotation.Autowired
    private PacketLossPolicy policy;

    private record ViewKey(int minutes, String group) {}
    private static final class Generation {
        final AvailabilitySnapshot snapshot;
        final List<Host> visibleHosts;
        final List<Host.Group> groups;
        final Set<String> disabled;
        private Generation filtered;
        final ConcurrentHashMap<ViewKey, AvailabilityDashboard.View> views=new ConcurrentHashMap<>();
        Generation(AvailabilitySnapshot snapshot) {
            this(snapshot, Set.of());
        }

        private Generation(AvailabilitySnapshot snapshot, Set<String> disabled) {
            this.snapshot=snapshot;
            this.disabled=disabled;
            visibleHosts=disabled.isEmpty() ? snapshot.hosts() : snapshot.hosts().stream()
                .filter(host -> !disabled.contains(host.id())).toList();
            groups=visibleHosts.stream().flatMap(h -> h.groups().stream()).distinct()
                .sorted(Comparator.comparing(Host.Group::name, String.CASE_INSENSITIVE_ORDER)).toList();
        }

        synchronized Generation visible(Set<String> disabled) {
            if (disabled.isEmpty()) return this;
            if (filtered == null || !filtered.disabled.equals(disabled)) filtered=new Generation(snapshot, disabled);
            return filtered;
        }
    }

    private Generation visibleGeneration() {
        var generation=current;
        return generation == null ? null : generation.visible(monitor.availabilityDisabledIds());
    }

    public AvailabilitySnapshotCache(PacketLossAnalysisService builder, AvailabilitySnapshotRepository repository,
        ZabbixService monitor) {
        this.builder=builder; this.repository=repository; this.monitor=monitor;
    }

    @PostConstruct
    public synchronized void restore() {
        try {
            var saved=repository.load();
            if (saved!=null) {
                current=new Generation(saved);
                LOG.info("event=AVAILABILITY_RESTORED version={} hosts={} built_at={}", saved.version(), saved.hosts().size(), saved.builtAt());
            }
        } catch (RuntimeException e) {
            LOG.error("event=AVAILABILITY_RESTORE_FAILED next_cycle=rebuild", e);
        }
    }

    /** Independent scheduler: database reads never run on the aggregation thread. */
    public synchronized void refresh() {
        long started=System.nanoTime();
        try {
            var catalogue = new LinkedHashMap<String, Host>();
            monitor.historicalHosts().forEach(h -> catalogue.put(h.id(), h));
            var active = List.copyOf(monitor.hosts());
            active.forEach(h -> catalogue.put(h.id(), h));
            var snapshot=builder.advance(List.copyOf(catalogue.values()), current==null ? null : current.snapshot);
            if (snapshot==null || snapshot.load().evaluatedAt()==null) return;
            snapshot = new AvailabilitySnapshot(snapshot.format(), snapshot.version(), snapshot.builtAt(),
                snapshot.to(), snapshot.load(), snapshot.hosts(), snapshot.periods(),
                active.stream().map(Host::id).collect(java.util.stream.Collectors.toSet()));
            var next=new Generation(snapshot);
            var encoded=repository.encode(snapshot);
            repository.save(snapshot, encoded); // Proxy returns only after the durable commit.
            current=next;
            LOG.info("event=AVAILABILITY_PUBLISHED version={} hosts={} periods={} compressed_bytes={} total_ms={}",
                snapshot.version(), snapshot.hosts().size(), snapshot.periods().size(), encoded.bytes(),
                (System.nanoTime()-started)/1_000_000);
        } catch (RuntimeException e) {
            LOG.error("event=AVAILABILITY_REFRESH_FAILED previous_version=preserved", e);
        }
    }

    public AvailabilityDashboard.Result query(int minutes, String groupId) {
        return query(minutes, groupId, false);
    }

    AvailabilityDashboard.Result query(int minutes, String groupId, boolean groupTable) {
        if (!AvailabilityDashboard.MINUTES.contains(minutes))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Período inválido");
        var generation=visibleGeneration();
        if (generation==null) return new AvailabilityDashboard.Result(List.of(), null);
        var groupIds = java.util.Arrays.stream(groupId.split(",")).filter(id -> !id.isEmpty()).collect(java.util.stream.Collectors.toSet());
        if (groupIds.stream().anyMatch(id -> !id.equals("__none__") && generation.groups.stream().noneMatch(g -> g.id().equals(id))))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Grupo indisponível");
        var key=new ViewKey(minutes, groupId);
        var view=generation.views.get(key);
        if (view==null) {
            var hosts=generation.visibleHosts;
            var selected=groupId.isEmpty() ? hosts : hosts.stream()
                .filter(h -> h.groups().stream().anyMatch(g -> groupIds.contains(g.id()))).toList();
            view=generation.snapshot.view(minutes, selected, policy);
            // Bound derived views; the immutable per-host generation always remains available.
            synchronized (generation.views) {
                var previous=generation.views.get(key);
                if (previous!=null) view=previous;
                else if (generation.views.size()<128) generation.views.put(key, view);
            }
        }
        if (!groupTable) return new AvailabilityDashboard.Result(generation.groups, view);
        var groups = new AvailabilityDashboard.GroupRows();
        var period = generation.snapshot.periods().get(minutes);
        for (var host : generation.visibleHosts) {
            if (!groupId.isEmpty() && host.groups().stream().noneMatch(g -> groupIds.contains(g.id()))) continue;
            var hostPeriod = period.hosts().get(host.id());
            groups.add(host, hostPeriod.total(), hostPeriod.status());
        }
        return new AvailabilityDashboard.Result(generation.groups, view, groups.rows());
    }

    AvailabilityDashboard.Result historical(int minutes, String groupId, Long from, Long to, Integer bucket,
        boolean groupTable) {
        var generation = visibleGeneration();
        if (generation == null) return new AvailabilityDashboard.Result(List.of(), null);
        var ids = new HashSet<>(Arrays.asList(groupId.split(",")));
        if (ids.stream().anyMatch(id -> !id.isEmpty() && !id.equals("__none__")
            && generation.groups.stream().noneMatch(g -> g.id().equals(id)))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Grupo indisponível");
        }
        var hosts = generation.visibleHosts.stream().filter(h -> groupId.isEmpty()
            || h.groups().stream().anyMatch(g -> ids.contains(g.id()))).toList();
        return historicalView(generation, hosts, minutes, from, to, bucket, groupTable);
    }

    AvailabilityDashboard.HostView hostView(int minutes, String hostId, Long from, Long to, Integer bucket) {
        var generation = visibleGeneration();
        if (generation == null) return null;
        var host = findHost(generation, hostId);
        var hosts = List.of(host);
        var view = from == null && bucket == null ? generation.snapshot.view(minutes, hosts, policy)
            : historicalView(generation, hosts, minutes, from, to, bucket, false).view();
        return new AvailabilityDashboard.HostView(host.name(), view);
    }

    private AvailabilityDashboard.Result historicalView(Generation generation, List<Host> hosts,
        int minutes, Long from, Long to, Integer bucket, boolean groupTable) {
        long end = to == null ? generation.snapshot.to() : to;
        long start = from == null ? AvailabilityPeriod.of(minutes).from(end) : from;
        int duration = (int) ((end - start) / 60_000);
        int automatic = AvailabilityPeriod.OPTIONS.stream().filter(p -> p.minutes() >= duration)
            .findFirst().orElse(AvailabilityPeriod.of(1051200)).bucketMinutes();
        int grouping = bucket == null ? automatic : bucket;
        if (grouping > 0 && duration / grouping > builder.maxPoints()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Selecione um agrupamento maior para este período");
        }
        var option = new AvailabilityPeriod(duration, "", grouping, 0);
        var groups = groupTable ? new AvailabilityDashboard.GroupRows() : null;
        var view = groupTable ? builder.historical(hosts, start, end, option, groups)
            : builder.historical(hosts, start, end, option);
        var activeIds = generation.snapshot.activeHostIds();
        var activeRows = view.hosts().stream().filter(row -> activeIds.contains(row.id())).toList();
        return new AvailabilityDashboard.Result(generation.groups, new AvailabilityDashboard.View(view.report(), activeRows),
            groups == null ? List.of() : groups.rows());
    }

    public record GroupTotal(String id, String name, int hosts, HostAvailabilityService.Metrics metrics,
        long observedMillis, String status) {}
    public record GroupTotals(long from, long to, String version, List<GroupTotal> groups) {}

    /** One generation, one pass over memberships; no time series or raw history reads. */
    public GroupTotals groupTotals(int minutes, List<Host> inventory) {
        AvailabilityPeriod.of(minutes);
        var generation = current;
        var period = generation == null ? null : generation.snapshot.periods().get(minutes);
        class Aggregate {
            String name;
            int hosts, participants, severity;
            AvailabilitySnapshot.Observation total = AvailabilitySnapshot.Observation.EMPTY;
        }
        var targets = new HashMap<String, String>();
        if (generation != null) generation.snapshot.hosts().forEach(h -> targets.put(h.id(), h.ip()));
        var totals = new LinkedHashMap<String, Aggregate>();
        var activeIds = inventory.stream().map(Host::id).collect(java.util.stream.Collectors.toSet());
        var catalogue = new LinkedHashMap<String, Host>();
        if (generation != null) generation.snapshot.hosts().stream()
            .filter(h -> !generation.snapshot.activeHostIds().contains(h.id()))
            .forEach(h -> catalogue.put(h.id(), h));
        inventory.forEach(h -> catalogue.put(h.id(), h));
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
        return new GroupTotals(period == null ? 0 : period.from(), generation == null ? 0 : generation.snapshot.to(),
            generation == null ? "" : generation.snapshot.version(), List.copyOf(rows));
    }

    public record MapMetric(String type, String id, HostAvailabilityService.Metrics metrics,
        Long lastSampleAt, Double availability) {
        public MapMetric(String type, String id, HostAvailabilityService.Metrics metrics) {
            this(type, id, metrics, null, metrics.operational());
        }
    }
    public record MapMetrics(long from, long to, String version, long builtAt, List<MapMetric> elements) {}

    /** Capture one published generation for every map element, without building time series. */
    public MapMetrics mapMetrics(int minutes, Set<String> groups, Set<String> hosts, List<Host> inventory) {
        AvailabilityPeriod.of(minutes);
        var generation = current;
        if (generation == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Carregando indicadores");
        var period = generation.snapshot.periods().get(minutes);
        if (period == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Período inválido");
        var totals = new LinkedHashMap<String, AvailabilitySnapshot.Observation>();
        groups.forEach(id -> totals.put("group:" + id, AvailabilitySnapshot.Observation.EMPTY));
        hosts.forEach(id -> totals.put("host:" + id, AvailabilitySnapshot.Observation.EMPTY));
        var parts = new HashMap<String,Map<Long,AvailabilitySnapshot.Observation>>();
        var averages = new HashMap<String,Map<Long,DoubleSummaryStatistics>>();
        var groupAvailability = new HashMap<String, DoubleSummaryStatistics>();
        var targets = new HashMap<String, Host>();
        generation.snapshot.hosts().forEach(h -> targets.put(h.id(), h));
        var catalogue = new LinkedHashMap<String, Host>();
        generation.snapshot.hosts().stream().filter(h -> !generation.snapshot.activeHostIds().contains(h.id()))
            .forEach(h -> catalogue.put(h.id(), h));
        inventory.forEach(h -> catalogue.put(h.id(), h));
        for (var host : catalogue.values()) {
            var previous = targets.get(host.id());
            var data = period.hosts().get(host.id());
            if (data == null || previous == null || !Objects.equals(previous.ip(), host.ip())
                || host.acknowledgedIcmpProblem()) continue;
            if (!hosts.contains(host.id()) && host.groups().stream().noneMatch(g -> groups.contains(g.id()))) continue;
            if (hosts.contains(host.id())) totals.put("host:" + host.id(), data.total());
            var segments = policy == null ? Map.<Long,AvailabilitySnapshot.Observation>of() : policy.segments(data.points());
            parts.put("host:" + host.id(),segments);
            Double availability = data.total().metrics().operational();
            host.groups().stream().map(Host.Group::id).distinct().filter(groups::contains).forEach(id -> {
                String key = "group:" + id;
                segments.forEach((version,obs) -> {
                    parts.computeIfAbsent(key,k -> new HashMap<>()).merge(version,obs,AvailabilitySnapshot.Observation::plus);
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
        return new MapMetrics(period.from(), generation.snapshot.to(), generation.snapshot.version(),
            generation.snapshot.builtAt(), elements);
    }

    public HostAvailabilityService.Report host(String id, int minutes) {
        var generation=visibleGeneration();
        if (generation==null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Carregando indicadores");
        return generation.snapshot.view(minutes, List.of(findHost(generation, id)), policy).report();
    }

    private Host findHost(Generation generation, String id) {
        return generation.visibleHosts.stream().filter(h -> h.id().equals(id)).findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Host indisponível"));
    }
}
