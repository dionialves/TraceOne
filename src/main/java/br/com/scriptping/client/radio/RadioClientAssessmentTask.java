package br.com.scriptping.client.radio;

import br.com.scriptping.accesspoint.*;
import br.com.scriptping.equipment.EquipmentProvider;
import br.com.scriptping.ixc.IxcClient;
import br.com.scriptping.scheduling.ScheduledTask;
import java.time.Clock;
import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Sequential AP assessment. The only automatic producer of persisted radio-client observations. */
@Component
public class RadioClientAssessmentTask implements ScheduledTask {
    private final AccessPointService aps;
    private final LatencyAssessmentService latency;
    private final RadioClientService clients;
    private static final int SAMPLES = 30;
    private static final long INTERVAL_MS = 1000;
    private final Clock clock;
    private final Sleeper sleeper;
    @FunctionalInterface interface Sleeper { void sleep(long millis) throws InterruptedException; }

    @org.springframework.beans.factory.annotation.Autowired
    public RadioClientAssessmentTask(AccessPointService aps, LatencyAssessmentService latency, RadioClientService clients) {
        this(aps, latency, clients, Clock.systemUTC(), Thread::sleep);
    }

    RadioClientAssessmentTask(AccessPointService aps, LatencyAssessmentService latency, RadioClientService clients,
                              Clock clock, Sleeper sleeper) {
        this.aps = aps; this.latency = latency; this.clients = clients;
        this.clock = clock; this.sleeper = sleeper;
    }
    @Override public String key() { return "radio-client-assessment"; }
    @Override public String label() { return "Avaliação de Cliente Rádio"; }
    @Override public Outcome execute(Map<String, String> parameters) throws Exception {
        return execute(parameters, new Context(UUID.randomUUID().toString(), detail -> {}));
    }
    @Override public Outcome execute(Map<String, String> parameters, Context context) throws Exception {
        validate(parameters);
        if (!latency.ready()) throw new IllegalStateException("Coletor indisponível; nenhuma avaliação iniciada.");
        var inventory = aps.list().stream().filter(ap -> "ACTIVE".equals(ap.status())).toList();
        if (inventory.isEmpty()) return Outcome.completed("Nenhum AP cadastrado para avaliação.");
        int done = 0, partial = 0, failed = 0;
        for (var ap : inventory) context.report().accept(new Detail(ap.hostId(), ap.name(), "PENDING", "Aguardando processamento."));
        for (var ap : inventory) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            context.report().accept(new Detail(ap.hostId(), ap.name(), "RUNNING", "Coletando clientes e avaliando 30 pacotes por destino."));
            try {
                if (!ap.available()) throw new IllegalStateException("AP indisponível no inventário importado.");
                var result = assess(ap, context.executionId());
                if (result.partial()) partial++; else done++;
                context.report().accept(new Detail(ap.hostId(), ap.name(), result.partial() ? "PARTIAL" : "COMPLETED", result.message()));
            } catch (InterruptedException interrupted) {
                context.report().accept(new Detail(ap.hostId(), ap.name(), "INTERRUPTED", "Processamento interrompido."));
                throw interrupted;
            } catch (Exception error) {
                failed++;
                LoggerFactory.getLogger(getClass()).warn("Radio assessment execution={} ap={} failed", context.executionId(), ap.hostId(), error);
                String message = error instanceof ResponseStatusException status
                    && status.getStatusCode().value() == 409 ? "AP ocupado por outra avaliação; nenhuma medição interrompida."
                    : !ap.available() ? "AP indisponível no inventário importado." : "Falha na consulta, medição ou gravação. Consulte os logs.";
                context.report().accept(new Detail(ap.hostId(), ap.name(), "FAILED", message));
            }
        }
        if (failed == inventory.size()) throw new IllegalStateException("Não foi possível avaliar nenhum AP. Consulte os detalhes por AP.");
        return new Outcome(partial + failed > 0, inventory.size() + " APs: " + done + " concluídos, "
            + partial + " com ressalvas e " + failed + " com falha.");
    }
    private Outcome assess(AccessPointService.Row ap, String executionId) throws InterruptedException {
        String owner = "task:" + executionId;
        latency.reserve(ap.hostId(), owner);
        LatencyAssessmentService.View view = null;
        try {
            var prepared = latency.prepareScheduled(ap.hostId());
            var initial = prepared.snapshot();
            var targets = new LinkedHashMap<String, List<IxcClient.Login>>();
            for (var row : initial.rows()) {
                String mac = connectedMac(row);
                if (mac != null) targets.putIfAbsent(mac, new ArrayList<>());
            }
            for (var login : prepared.logins()) {
                if (targets.containsKey(login.mac)) targets.get(login.mac).add(login);
            }
            if (prepared.targets().size() == 1) {
                clients.persistCollection(new RadioCollection.Batch(executionId, ap.hostId(), ap.name(),
                    clock.millis(), List.of(), List.of(), List.of(), initial, prepared.ixcAvailable()));
                return Outcome.completed("Nenhum cliente wireless conectado.");
            }

            var discovered = new LinkedHashMap<String, RadioCollection.Sample>();
            observe(discovered, initial, targets);
            var samples = new LinkedHashMap<String, RadioCollection.Sample>();
            EquipmentProvider.Snapshot latest = initial;
            view = latency.startScheduled(prepared, SAMPLES, owner);
            long nextRead = clock.millis() + INTERVAL_MS;
            boolean readFailure = false;
            for (int round = 0; round < SAMPLES; round++) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                long wait = nextRead - clock.millis();
                if (wait > 0) sleeper.sleep(wait);
                nextRead = clock.millis() + INTERVAL_MS;
                try {
                    var snapshot = aps.read(ap.hostId(), "wireless", null, false);
                    if ((snapshot.warning() == null || snapshot.warning().isBlank())
                            && snapshot.measuredAt() > latest.measuredAt()) {
                        latest = snapshot;
                        observe(samples, snapshot, targets);
                    } else readFailure = true;
                } catch (ResponseStatusException error) {
                    readFailure = true;
                }
            }
            while (!view.completed() && !view.failed()) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                view = latency.read(ap.hostId(), view.id(), owner);
                if (!view.completed() && !view.failed()) sleeper.sleep(INTERVAL_MS);
            }
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if (latest == initial) throw new IllegalStateException("Nenhuma rodada wireless válida.");

            var captured = List.copyOf(samples.values());
            var measured = latency.measurements(view);
            var batch = new RadioCollection.Batch(executionId, ap.hostId(), ap.name(), clock.millis(),
                List.copyOf(discovered.values()), captured, measured, withLogins(latest, targets), prepared.ixcAvailable());
            clients.persistCollection(batch);
            var counts = new HashMap<String, Integer>();
            captured.forEach(sample -> counts.merge(sample.mac(), 1, Integer::sum));
            long complete = counts.values().stream().filter(count -> count == SAMPLES).count();
            boolean partial = !prepared.ixcAvailable() || readFailure || view.failed() || complete < targets.size()
                || prepared.targets().stream().skip(1).anyMatch(target -> target.warning() != null)
                || view.results().stream().anyMatch(result -> result.target().warning() != null
                    || result.samples().stream().filter(point -> point.loss() != null).count() < SAMPLES);
            return new Outcome(partial, targets.size() + " clientes identificados; " + counts.size() + " com leitura wireless; "
                + complete + " com 30 amostras; " + measured.size() + " com medição ICMP."
                + (!prepared.ixcAvailable() ? " Consulta ao IXC indisponível." : "")
                + (readFailure ? " Houve rodadas wireless sem leitura válida." : "")
                + (view.failed() ? " Avaliação de latência incompleta." : ""));
        } finally {
            try { if (view != null) latency.stop(ap.hostId(), view.id(), owner); }
            finally { latency.release(ap.hostId(), owner); }
        }
    }

    private static String connectedMac(Map<String, String> row) {
        if ("disconnected".equals(row.get("connection-status"))) return null;
        try { return IxcClient.normalizeMac(row.get("mac-address")); }
        catch (ResponseStatusException invalid) { return null; }
    }

    private static List<String> loginNames(List<IxcClient.Login> matches) {
        return matches.stream().map(login -> login.pppoe.strip()).filter(name -> !name.isBlank()).distinct().toList();
    }

    private void observe(Map<String, RadioCollection.Sample> samples, EquipmentProvider.Snapshot snapshot,
                         Map<String, List<IxcClient.Login>> targets) {
        for (var row : snapshot.rows()) {
            String mac = connectedMac(row);
            var matches = targets.get(mac);
            if (matches == null) continue;
            var ips = matches.stream().map(login -> login.ip.strip()).filter(br.com.scriptping.IpAddress::isValid).distinct().toList();
            var raw = new LinkedHashMap<>(row);
            if (ips.size() == 1) raw.put("ip-address", ips.getFirst());
            samples.putIfAbsent(mac + "/" + snapshot.measuredAt(), new RadioCollection.Sample(snapshot.measuredAt(), mac,
                Collections.unmodifiableMap(raw), loginNames(matches)));
        }
    }

    private EquipmentProvider.Snapshot withLogins(EquipmentProvider.Snapshot snapshot, Map<String, List<IxcClient.Login>> targets) {
        var rows = snapshot.rows().stream().map(row -> {
            var names = loginNames(targets.getOrDefault(connectedMac(row), List.of()));
            if (names.size() != 1) return row;
            var enriched = new LinkedHashMap<>(row);
            enriched.put("recorded-login", names.getFirst());
            return enriched;
        }).toList();
        return new EquipmentProvider.Snapshot(snapshot.measuredAt(), rows, null);
    }
}
