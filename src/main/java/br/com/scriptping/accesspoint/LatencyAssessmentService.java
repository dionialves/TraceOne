package br.com.scriptping.accesspoint;

import br.com.scriptping.ingestion.ClientPingSessions;
import br.com.scriptping.ingestion.CollectorClient;
import br.com.scriptping.ixc.IxcClient;
import java.util.*;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@org.springframework.stereotype.Service
public class LatencyAssessmentService {
    private static final Logger log = LoggerFactory.getLogger(LatencyAssessmentService.class);
    private final AccessPointService aps;
    private final IxcClient ixc;
    private final ClientPingSessions pings;
    private final CollectorClient collector;
    private final Map<String, Assessment> assessments = new HashMap<>();
    private final Map<String, View> finalViews = new HashMap<>();
    private final Clock clock;
    public record Target(String name, String mac, String ip, String warning) {}
    public record Result(Target target, List<ClientPingSessions.Point> samples) {}
    public record View(String id, long startedAt, long endsAt, List<Result> results, int packetCount, boolean completed, boolean failed) {}
    private record Assessment(String id, String host, String owner, long start, long end,
        List<Target> targets, List<String> probes, int packets) {}

    @org.springframework.beans.factory.annotation.Autowired
    public LatencyAssessmentService(AccessPointService aps, IxcClient ixc,
        ClientPingSessions pings, CollectorClient collector) {
        this(aps, ixc, pings, collector, Clock.systemUTC());
    }
    LatencyAssessmentService(AccessPointService aps, IxcClient ixc,
        ClientPingSessions pings, CollectorClient collector, Clock clock) {
        this.aps = aps; this.ixc = ixc; this.pings = pings; this.collector = collector;
        this.clock = clock;
    }
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 1000)
    public synchronized void cleanup() {
        long now = clock.millis();
        for (var assessment : List.copyOf(assessments.values())) {
            if (!finalViews.containsKey(assessment.id) && expiresAt(assessment) > now) view(assessment);
        }
        assessments.values().removeIf(a -> expiresAt(a) <= now);
        finalViews.keySet().retainAll(assessments.keySet());
    }
    public record Prepared(String host, br.com.scriptping.equipment.EquipmentProvider.Snapshot snapshot,
        List<IxcClient.Login> logins, List<Target> targets, boolean ixcAvailable, Set<String> activeLogins) {
        public Prepared(String host, br.com.scriptping.equipment.EquipmentProvider.Snapshot snapshot,
                List<IxcClient.Login> logins, List<Target> targets, boolean ixcAvailable) {
            this(host, snapshot, logins, targets, ixcAvailable, null);
        }
    }
    private final Map<String, String> reservations = new HashMap<>();
    public long now() { return clock.millis(); }
    public boolean enabled() { return collector.enabled(); }
    public boolean ready() { return collector.enabled() && org.springframework.boot.actuate.health.Status.UP.equals(collector.health().getStatus()); }
    public synchronized void reserve(String host, String owner) {
        if (reservations.containsKey(host) || assessments.values().stream().anyMatch(a -> a.host.equals(host)
                && !finalViews.containsKey(a.id) && a.end > clock.millis()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Já existe uma avaliação em andamento neste AP.");
        reservations.put(host, owner);
    }
    public synchronized void release(String host, String owner) { reservations.remove(host, owner); }
    public List<Target> targets(String host) { return prepare(host).targets(); }
    public Prepared prepare(String host) {
        var ap = aps.host(host);
        return prepare(ap, aps.read(host, "wireless", null), false);
    }

    public Prepared prepareScheduled(String host, br.com.scriptping.equipment.EquipmentProvider.Snapshot snapshot) {
        return prepare(aps.host(host), snapshot, true);
    }

    private Prepared prepare(br.com.scriptping.zabbix.Host ap,
            br.com.scriptping.equipment.EquipmentProvider.Snapshot snapshot, boolean scheduled) {
        String host = ap.id();
        if (snapshot.warning() != null && !snapshot.warning().isBlank())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, snapshot.warning());
        // The scheduled radio collection also uses this preparation. Capture overview once per assessment.
        try {
            aps.read(host, "overview", null);
        } catch (ResponseStatusException | DataAccessException error) {
            log.warn("Não foi possível atualizar a visão geral do AP {} durante a avaliação: {}", host, error.getMessage());
        }
        var macs = new LinkedHashSet<String>();
        var unidentified = new ArrayList<Target>();
        for (var row : snapshot.rows()) {
            if ("disconnected".equals(row.get("connection-status"))) continue;
            try { macs.add(IxcClient.normalizeMac(row.get("mac-address"))); }
            catch (ResponseStatusException ignored) {
                unidentified.add(new Target("Cliente wireless", Objects.requireNonNullElse(row.get("mac-address"), ""),
                    "", "MAC ausente ou inválido; não foi possível consultar o IP."));
            }
        }
        if (!scheduled && macs.size() + unidentified.size() > 255) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
            "A avaliação suporta até 255 clientes por AP.");
        List<IxcClient.Login> logins = List.of();
        String warning = null;
        Set<String> activeLogins = null;
        try {
            if (scheduled) {
                var directory = ixc.findActiveRadioLogins();
                logins = directory.logins();
                activeLogins = directory.activeLogins();
            } else logins = ixc.findByMacs(macs);
        }
        catch (ResponseStatusException error) { warning = "IP indisponível: consulta ao IXC falhou."; }
        var result = new ArrayList<Target>();
        result.add(new Target(ap.name() + " (AP)", "", ap.ip(),
            ClientPingSessions.isIpv4(ap.ip()) ? null : "AP sem IPv4 válido."));
        for (String mac : macs) {
            var matches = logins.stream().filter(l -> mac.equals(l.mac)).toList();
            var ips = matches.stream().map(l -> l.ip.strip()).filter(ClientPingSessions::isIpv4).distinct().toList();
            var names = matches.stream().map(l -> l.pppoe.strip()).filter(n -> !n.isBlank()).distinct().toList();
            String name = names.size() == 1 ? names.getFirst() : mac;
            result.add(new Target(name, mac, ips.size() == 1 ? ips.getFirst() : "",
                scheduled && names.size() != 1 ? "Sem login IXC inequívoco." :
                ips.size() == 1 ? null : warning != null ? warning : ips.isEmpty()
                    ? "Sem IPv4 válido no IXC." : "Mais de um IPv4 no IXC."));
        }
        result.addAll(unidentified);
        return new Prepared(host, snapshot, List.copyOf(logins), List.copyOf(result), warning == null, activeLogins);
    }
    public View start(String host, int packets, String owner) {
        if (!Set.of(5, 10, 30, 60).contains(packets))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Selecione 5, 10, 30 ou 60 pacotes.");
        synchronized (this) {
            if (reservations.containsKey(host) && !owner.equals(reservations.get(host)))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "AP reservado para avaliação agendada.");
        }
        if (!collector.enabled()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Coletor desabilitado.");
        return startPrepared(prepare(host), packets, owner);
    }
    public synchronized View startPrepared(Prepared prepared, int packets, String owner) {
        return startPrepared(prepared, packets, owner, true);
    }

    public synchronized View startScheduled(Prepared prepared, int packets, String owner) {
        return startPrepared(prepared, packets, owner, false);
    }

    private View startPrepared(Prepared prepared, int packets, String owner, boolean includeAp) {
        String host = prepared.host();
        if (!Set.of(5, 10, 30, 60).contains(packets))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Selecione 5, 10, 30 ou 60 pacotes.");
        long now = clock.millis();
        assessments.values().removeIf(a -> expiresAt(a) <= now);
        finalViews.keySet().retainAll(assessments.keySet());
        if (!collector.enabled()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Coletor desabilitado.");
        if (assessments.values().stream().anyMatch(a -> a.host.equals(host) && !finalViews.containsKey(a.id) && a.end > now))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Já existe uma avaliação em andamento neste AP.");
        if (reservations.containsKey(host) && !owner.equals(reservations.get(host)))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "AP reservado para avaliação agendada.");
        var targets = new ArrayList<>(includeAp ? prepared.targets() : prepared.targets().subList(1, prepared.targets().size()));
        if (includeAp && targets.getFirst().warning() != null)
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, targets.getFirst().warning());
        long start = clock.millis(), end = start + packets * 1000L + 30000;
        var probes = new ArrayList<String>();
        try {
            for (int i = 0; i < targets.size(); i++) {
                var target = targets.get(i);
                try {
                    probes.add(target.warning() == null
                        ? pings.startPackets(host, owner, target.ip(), packets, end).id() : "");
                } catch (ResponseStatusException error) {
                    if (includeAp || error.getStatusCode().value() != 503) throw error;
                    targets.set(i, new Target(target.name(), target.mac(), target.ip(), error.getReason()));
                    probes.add("");
                }
            }
        } catch (RuntimeException error) {
            probes.stream().filter(p -> !p.isEmpty()).forEach(p -> pings.stop(p, host, owner));
            collector.refreshClientPings();
            throw error;
        }
        var assessment = new Assessment(UUID.randomUUID().toString(), host, owner, start, end, targets, probes, packets);
        assessments.put(assessment.id, assessment);
        collector.refreshClientPings();
        return view(assessment);
    }
    public synchronized View read(String host, String id, String owner) { return view(owned(host, id, owner)); }
    public synchronized void stop(String host, String id, String owner) {
        var assessment = owned(host, id, owner);
        assessment.probes.stream().filter(p -> !p.isEmpty()).forEach(p -> pings.stop(p, host, owner));
        assessments.remove(id); finalViews.remove(id); collector.refreshClientPings();
    }
    private Assessment owned(String host, String id, String owner) {
        var assessment = assessments.get(id);
        if (assessment == null || !assessment.host.equals(host) || !assessment.owner.equals(owner)
            || expiresAt(assessment) <= clock.millis())
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Avaliação encerrada ou expirada.");
        return assessment;
    }
    private long expiresAt(Assessment a) {
        var finalView = finalViews.get(a.id);
        return (finalView == null ? a.end : finalView.endsAt()) + 300000;
    }
    private View view(Assessment a) {
        var completed = finalViews.get(a.id);
        if (completed != null) return completed;
        var results = new ArrayList<Result>();
        for (int i = 0; i < a.targets.size(); i++) results.add(new Result(a.targets.get(i),
            a.probes.get(i).isEmpty() ? List.of() : pings.read(a.probes.get(i), a.host, a.owner).samples()));
        boolean complete = true;
        for (var result : results) {
            if (result.target.warning() == null && result.samples.size() < a.packets) complete = false;
        }
        boolean failed = !complete && clock.millis() >= a.end;
        var view = new View(a.id, a.start, complete || failed ? clock.millis() : a.end,
            List.copyOf(results), a.packets, complete, failed);
        if (complete || failed) {
            finalViews.put(a.id, view);
        }
        return view;
    }
    public List<br.com.scriptping.client.radio.RadioCollection.Latency> measurements(View view) {
        var tests = new ArrayList<br.com.scriptping.client.radio.RadioCollection.Latency>();
        for (var result : view.results()) {
            if (result.target().mac().isBlank() || result.target().warning() != null) continue;
            var measured = result.samples().stream().filter(p -> p.loss() != null).toList();
            if (measured.isEmpty()) continue;
            var replies = measured.stream().filter(p -> p.latency() != null).toList();
            long lost = measured.stream().filter(p -> p.loss() > 0).count();
            var stats = new LinkedHashMap<String, Object>();
            stats.put("latency", replies.isEmpty() ? null : replies.stream().mapToDouble(p -> p.latency()).average().orElseThrow());
            stats.put("loss", lost * 100d / measured.size());
            stats.put("replies", replies.size()); stats.put("lost", lost); stats.put("total", measured.size());
            stats.put("ip", result.target().ip()); stats.put("startedAt", view.startedAt());
            tests.add(new br.com.scriptping.client.radio.RadioCollection.Latency(result.target().mac(), view.endsAt(), Collections.unmodifiableMap(stats)));
        }
        return List.copyOf(tests);
    }
}
