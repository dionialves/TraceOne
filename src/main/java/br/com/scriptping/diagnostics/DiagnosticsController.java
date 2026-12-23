package br.com.scriptping.diagnostics;

import br.com.scriptping.zabbix.*;
import br.com.scriptping.ingestion.ClientPingSessions;
import br.com.scriptping.ingestion.CollectorClient;
import br.com.scriptping.ingestion.PingSample;
import jakarta.servlet.http.HttpSession;
import java.util.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.http.*;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@Controller
public class DiagnosticsController {
    private final ZabbixService inventory;
    private final ZabbixClient zabbix;
    private final NamedParameterJdbcTemplate jdbc;
    private final CollectorClient collector;
    private final ClientPingSessions sessions;

    public DiagnosticsController(ZabbixService inventory, ZabbixClient zabbix,
            NamedParameterJdbcTemplate jdbc, CollectorClient collector, ClientPingSessions sessions) {
        this.inventory = inventory;
        this.zabbix = zabbix;
        this.jdbc = jdbc;
        this.collector = collector;
        this.sessions = sessions;
    }

    @GetMapping({"/diagnostico/grupos", "/diagnostico/grupos/{id}"})
    public String page(org.springframework.ui.Model model) {
        model.addAttribute("groups", inventory.hosts().stream().flatMap(h -> h.groups().stream()).distinct()
            .sorted(Comparator.comparing(Host.Group::name, String.CASE_INSENSITIVE_ORDER)).toList());
        return "diagnostics";
    }

    private List<Host> hosts(String id) {
        var hosts = inventory.hosts().stream()
            .filter(h -> h.groups().stream().anyMatch(g -> g.id().equals(id))).toList();
        if (hosts.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Grupo não encontrado no inventário monitorado");
        return hosts;
    }

    public record Group(String id, String name, long hosts) {}
    @GetMapping("/api/diagnostics/groups")
    @ResponseBody
    public ResponseEntity<List<Group>> groups() {
        var hosts = inventory.hosts();
        var groups = hosts.stream().flatMap(h -> h.groups().stream()).distinct()
            .sorted(Comparator.comparing(Host.Group::name, String.CASE_INSENSITIVE_ORDER))
            .map(g -> new Group(g.id(), g.name(), hosts.stream().filter(h -> h.groups().contains(g)).count())).toList();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(groups);
    }

    public record PingRun(String id) {}

    @PostMapping("/api/diagnostics/groups/{id}/live")
    @ResponseBody
    public ResponseEntity<PingRun> startPing(@PathVariable String id, HttpSession owner) {
        var run = collector.startGroupPing(id, owner.getId(), hosts(id));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new PingRun(run.id()));
    }

    @DeleteMapping("/api/diagnostics/groups/{id}/live/{run}")
    @ResponseBody
    public ResponseEntity<Void> stopPing(@PathVariable String id, @PathVariable String run, HttpSession owner) {
        if (sessions.stopGroup(run, id, owner.getId())) collector.refreshClientPings();
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> error(ResponseStatusException ex) {
        return ResponseEntity.status(ex.getStatusCode()).cacheControl(CacheControl.noStore())
            .body(Map.of("message", Objects.requireNonNullElse(ex.getReason(), "Diagnóstico indisponível.")));
    }

    public record Live(String id, Long measuredAt, Double ping, Double loss, String state, String pingState, String lossState) {
        Live(String id, Long measuredAt, Double ping, Double loss, String state) {
            this(id,measuredAt,ping,loss,state,null,null);
        }
    }
    @GetMapping("/api/diagnostics/groups/{id}/live")
    @ResponseBody
    public ResponseEntity<List<Live>> live(@PathVariable String id, @RequestParam(required = false) Long since,
            @RequestParam(required = false) String run, HttpSession owner) {
        var hosts = hosts(id);
        long now = System.currentTimeMillis();
        var execution = run == null ? null : sessions.readGroup(run, id, owner.getId());
        // Temporary probes use synthetic IDs so they never enter the host availability history.
        var probes = execution == null ? Map.<String, String>of() : execution.probes();
        var cutoff = execution == null ? since : Long.valueOf(execution.startedAt());
        var samples = new HashMap<String, List<PingSample>>();
        jdbc.query("SELECT id,host_id,target,measured_at,latency,error FROM ping_sample WHERE host_id IN (:ids) AND measured_at >= :since ORDER BY measured_at DESC,id DESC",
            Map.of("ids", hosts.stream().map(h -> probes.getOrDefault(h.id(), h.id())).toList(),
                "since", cutoff == null ? now - config().seconds("pingAge") : Math.min(cutoff, now)), rs -> {
                var sample = new PingSample(rs.getLong("id"), rs.getString("host_id"),
                    rs.getString("target"), rs.getLong("measured_at"), (Double) rs.getObject("latency"), rs.getString("error"));
                samples.computeIfAbsent(sample.hostId(), key -> new ArrayList<>()).add(sample);
            });
        var result = hosts.stream().map(h -> {
            if (execution != null && !CollectorClient.pingable(h)) return new Live(h.id(), null, null, null, "Sem IPv4 válido");
            if (execution == null && h.acknowledgedIcmpProblem()) return new Live(h.id(), null, null, null, "Não monitorado — incidente reconhecido");
            var rows = samples.getOrDefault(probes.getOrDefault(h.id(), h.id()), List.of()).stream().filter(s -> s.target().equals(h.ip())).toList();
            if (rows.isEmpty()) return new Live(h.id(), null, null, null, "Sem dados recentes");
            var latest = rows.getFirst();
            long valid = rows.stream().filter(s -> s.outcome() != 2).count();
            Double loss = valid == 0 ? null : 100d * rows.stream().filter(s -> s.outcome() == 1).count() / valid;
            Double ping = rows.stream().filter(s -> s.outcome() == 0 && s.latency() != null)
                .mapToDouble(s -> s.latency()).average().stream().boxed().findFirst().orElse(null);
            var segments = new HashMap<Long,br.com.scriptping.availability.HostAvailabilityService.Counts>();
            for (var row : rows) {
                long version=settings==null ? 0 : settings.state().at(row.measuredAt()).start();
                var count=segments.computeIfAbsent(version,ignored -> new br.com.scriptping.availability.HostAvailabilityService.Counts());
                if (row.outcome()==PingSample.SUCCESS) { count.h++; count.sum+=row.latency(); }
                else if (row.outcome()==PingSample.LOSS) count.p++;
            }
            String pingState="SEM_DADOS", lossState="SEM_DADOS";
            for (var entry:segments.entrySet()) {
                var v=settings==null ? config() : settings.at(entry.getKey());
                var m=entry.getValue().metrics();
                pingState=br.com.scriptping.availability.PacketLossPolicy.worst(pingState,v.latency(m.latency()));
                lossState=br.com.scriptping.availability.PacketLossPolicy.worst(lossState,v.loss(m.loss()));
            }
            boolean stale = now - latest.measuredAt() > config().seconds("stale");
            return new Live(h.id(), latest.measuredAt(), stale && cutoff == null ? null : ping, stale && cutoff == null ? null : loss,
                stale ? "Coleta atrasada" : latest.outcome() == 0 ? "Respondendo" : latest.outcome() == 1 ? "Sem resposta" : "Falha na coleta",pingState,lossState);
        }).toList();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private br.com.scriptping.availability.AvailabilitySettings settings;
    private br.com.scriptping.availability.AvailabilitySettings.Values config() {
        return settings==null ? br.com.scriptping.availability.AvailabilitySettings.seed() : settings.current();
    }
    private Limits limits() {
        var v=settings==null ? config() : settings.active();
        return new Limits(v.get("critical"),v.get("normalLoss"),v.get("criticalLoss"));
    }
    public record Limits(double latency, double lossNormal, double lossCritical) {}
    public record Details(List<Host> hosts, Map<String, Map<String, String>> equipment,
        Map<String, Integer> incidents, Map<String, Map<Integer, Long>> incidentSeverities, String warning, Limits limits) {}
    @GetMapping("/api/diagnostics/groups/{id}/details")
    @ResponseBody
    public ResponseEntity<Details> details(@PathVariable String id) {
        var hosts = hosts(id);
        var ids = hosts.stream().map(Host::id).toList();
        Map<String, Map<String, String>> equipment = Map.of();
        var incidents = new HashMap<String, Integer>();
        var incidentSeverities = new HashMap<String, Map<Integer, Long>>();
        String warning = "";
        try { equipment = zabbix.diagnosticInventory(ids); }
        catch (Exception ex) { warning = "Inventário do equipamento indisponível. "; }
        try {
            zabbix.activeIncidents(ids).forEach((key, value) -> {
                incidents.put(key, value.size());
                incidentSeverities.put(key, value.stream().collect(java.util.stream.Collectors.groupingBy(
                    ZabbixClient.Incident::severity, java.util.stream.Collectors.counting())));
            });
        }
        catch (Exception ex) { warning += "Incidentes indisponíveis."; }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Details(hosts, equipment, incidents, incidentSeverities, warning, limits()));
    }
}
