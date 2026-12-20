package br.com.scriptping.client.radio;

import br.com.scriptping.accesspoint.*;
import br.com.scriptping.equipment.EquipmentProvider;
import br.com.scriptping.equipment.EquipmentConnectionFailure;
import br.com.scriptping.ixc.IxcClient;
import br.com.scriptping.scheduling.ScheduledTask;
import java.time.Clock;
import java.util.function.Consumer;
import java.util.concurrent.CancellationException;
import java.io.UncheckedIOException;
import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** One shared AP assessment for scheduled and on-demand collections. */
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
        var inventory = aps.list().stream().filter(ap -> "ACTIVE".equals(ap.status())).toList();
        if (inventory.isEmpty()) return Outcome.completed("Nenhum AP cadastrado para avaliação.");
        int done = 0, failed = 0;
        for (var ap : inventory) context.report().accept(new Detail(ap.hostId(), ap.name(), "PENDING", "Aguardando processamento."));
        for (var ap : inventory) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            context.report().accept(new Detail(ap.hostId(), ap.name(), "RUNNING", "Coletando clientes e avaliando 30 pacotes por destino."));
            try {
                if (!ap.available()) throw new IllegalStateException("AP indisponível no inventário importado.");
                var result = assess(ap.hostId(), ap.name(), context.executionId(), Progress.NONE);
                done++;
                context.report().accept(new Detail(ap.hostId(), ap.name(), "COMPLETED", result));
            } catch (InterruptedException interrupted) {
                context.report().accept(new Detail(ap.hostId(), ap.name(), "INTERRUPTED", "Processamento interrompido."));
                throw interrupted;
            } catch (Exception error) {
                if (Thread.currentThread().isInterrupted()) {
                    context.report().accept(new Detail(ap.hostId(), ap.name(), "INTERRUPTED", "Processamento interrompido."));
                    throw new InterruptedException();
                }
                failed++;
                LoggerFactory.getLogger(getClass()).warn("Radio assessment execution={} ap={} failed", context.executionId(), ap.hostId(), error);
                String message = error instanceof ResponseStatusException status
                    && status.getStatusCode().value() == 409 ? "AP ocupado por outra avaliação; nenhuma medição interrompida."
                    : !ap.available() ? "AP indisponível no inventário importado." : EquipmentConnectionFailure.reason(error);
                context.report().accept(new Detail(ap.hostId(), ap.name(), "FAILED", message));
            }
        }
        if (failed == inventory.size()) throw new IllegalStateException("Não foi possível avaliar nenhum AP. Consulte os detalhes por AP.");
        return new Outcome(failed > 0, inventory.size() + " APs: " + done + " concluídos e " + failed + " com falha.");
    }

    public record Step(boolean warning, String message, String progressKey) {
        public Step(boolean warning, String message) { this(warning, message, null); }
    }
    public record Progress(Consumer<Step> log, Runnable check, Runnable beginCommit) {
        static final Progress NONE = new Progress(step -> {}, () -> {}, () -> {});
        void step(String message) { log.accept(new Step(false, message)); }
        void warn(String message) { log.accept(new Step(true, message)); }
        void update(String key, String message) { log.accept(new Step(false, message, key)); }
    }

    public String refresh(String hostId, String executionId, Progress progress) throws InterruptedException {
        var ap = aps.host(hostId);
        var configuration = aps.configuration(hostId);
        if (!"ACTIVE".equals(configuration.status())) {
            throw new ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,
                "O AP precisa ter uma configuração de acesso ativa."
                    + (configuration.message() == null || configuration.message().isBlank() ? "" : " " + configuration.message()));
        }
        return assess(hostId, ap.name(), executionId, progress);
    }

    private String assess(String hostId, String name, String executionId, Progress progress) throws InterruptedException {
        String owner = "task:" + executionId;
        progress.check().run();
        progress.step("Reservando o AP para atualização.");
        latency.reserve(hostId, owner);
        try {
            // A returned live reading confirms that the AP was contacted, even when the provider
            // reports an incomplete wireless query. Do not classify later collection errors as AP failures.
            progress.check().run();
            progress.step("Conectando ao AP e consultando a tabela wireless.");
            var initial = aps.read(hostId, "wireless", null, false);
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            progress.check().run();
            try {
                return assessConnected(hostId, name, executionId, owner, initial, progress);
            } catch (CancellationException | UncheckedIOException error) {
                throw error;
            } catch (RuntimeException error) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                LoggerFactory.getLogger(getClass()).warn("Radio assessment execution={} ap={} connected but collection incomplete",
                    executionId, hostId, error);
                return "Conexão com o AP realizada. Não foi possível finalizar a coleta ou gravação. Consulte os logs.";
            }
        } finally {
            latency.release(hostId, owner);
        }
    }

    private String assessConnected(String hostId, String name, String executionId, String owner,
            EquipmentProvider.Snapshot initial, Progress progress) throws InterruptedException {
        if (initial.warning() != null && !initial.warning().isBlank())
            return "Conexão com o AP realizada. " + initial.warning();
        LatencyAssessmentService.View view = null;
        try {
            progress.step("Atualizando a visão geral do AP e consultando os logins ativos no IXC.");
            var prepared = latency.prepareScheduled(hostId, initial);
            progress.check().run();
            if (!prepared.ixcAvailable()) progress.warn("Consulta ao IXC indisponível. Os vínculos existentes serão preservados.");
            var targets = new LinkedHashMap<String, List<IxcClient.Login>>();
            for (var row : initial.rows()) {
                String mac = connectedMac(row);
                if (mac != null) targets.putIfAbsent(mac, new ArrayList<>());
            }
            for (var login : prepared.logins()) {
                if (targets.containsKey(login.mac)) targets.get(login.mac).add(login);
            }
            progress.step(targets.size() + " clientes wireless identificados.");
            if (prepared.targets().size() == 1) {
                progress.step("Atualizando inventário, status e vínculos dos clientes cadastrados.");
                progress.beginCommit().run();
                clients.persistCollection(new RadioCollection.Batch(executionId, hostId, name,
                    clock.millis(), List.of(), List.of(), List.of(), initial, prepared.ixcAvailable(), prepared.activeLogins(), prepared.logins()));
                return "Nenhum cliente wireless conectado.";
            }

            var discovered = new LinkedHashMap<String, RadioCollection.Sample>();
            observe(discovered, initial, targets);
            var samples = new LinkedHashMap<String, RadioCollection.Sample>();
            EquipmentProvider.Snapshot latest = initial;
            boolean latencyFailure = false;
            progress.step("Iniciando 30 pings por cliente elegível.");
            try {
                if (latency.ready()) view = latency.startScheduled(prepared, SAMPLES, owner);
                else latencyFailure = true;
            } catch (RuntimeException error) {
                latencyFailure = true;
                LoggerFactory.getLogger(getClass()).warn("Não foi possível iniciar a medição ICMP do AP {}", hostId, error);
            }
            if (latencyFailure) progress.warn("Coletor ICMP indisponível. A leitura wireless continuará.");
            long nextRead = clock.millis() + INTERVAL_MS;
            boolean readFailure = false;
            for (int round = 0; round < SAMPLES; round++) {
                progress.check().run();
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                long wait = nextRead - clock.millis();
                if (wait > 0) sleeper.sleep(wait);
                nextRead = clock.millis() + INTERVAL_MS;
                progress.check().run();
                progress.update("wireless-samples", "Coletando amostra wireless " + (round + 1) + " de " + SAMPLES + ".");
                try {
                    var snapshot = aps.read(hostId, "wireless", null, false);
                    if ((snapshot.warning() == null || snapshot.warning().isBlank())
                            && snapshot.measuredAt() > latest.measuredAt()) {
                        latest = snapshot;
                        observe(samples, snapshot, targets);
                    } else {
                        readFailure = true;
                        progress.warn("Rodada wireless sem leitura válida.");
                    }
                } catch (ResponseStatusException error) {
                    readFailure = true;
                    progress.warn("Não foi possível ler a tabela wireless nesta rodada: " + EquipmentConnectionFailure.reason(error));
                }
            }
            if (view != null && !view.completed() && !view.failed()) progress.step("Aguardando a conclusão das medições ICMP.");
            while (view != null && !view.completed() && !view.failed()) {
                progress.check().run();
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                try {
                    view = latency.read(hostId, view.id(), owner);
                } catch (RuntimeException error) {
                    latencyFailure = true;
                    LoggerFactory.getLogger(getClass()).warn("Não foi possível consultar a medição ICMP do AP {}", hostId, error);
                    break;
                }
                if (!view.completed() && !view.failed()) sleeper.sleep(INTERVAL_MS);
            }
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            progress.check().run();
            if (latest == initial) {
                progress.warn("Nenhuma rodada wireless válida; utilizando o inventário da leitura inicial.");
                progress.beginCommit().run();
                clients.persistInventory(new RadioCollection.Batch(executionId, hostId, name, clock.millis(),
                    List.copyOf(discovered.values()), List.of(), List.of(), withLogins(initial, targets),
                    prepared.ixcAvailable(), prepared.activeLogins(), prepared.logins()));
                return "Conexão com o AP realizada. Inventário atualizado pela leitura inicial; nenhuma rodada wireless válida.";
            }

            for (var row : latest.rows()) {
                String mac = connectedMac(row);
                if (mac != null) targets.computeIfAbsent(mac, key -> prepared.logins().stream()
                    .filter(login -> key.equals(login.mac)).toList());
            }
            // Include late arrivals in the inventory, without inventing earlier measurements.
            var finalDiscovered = new LinkedHashMap<String, RadioCollection.Sample>();
            observe(finalDiscovered, latest, targets);
            var known = new HashSet<String>();
            discovered.values().forEach(sample -> known.add(sample.mac()));
            finalDiscovered.values().stream().filter(sample -> known.add(sample.mac()))
                .forEach(sample -> discovered.put(sample.mac() + "/" + sample.at(), sample));
            progress.step("Consolidando médias wireless, latência e perda de pacotes.");
            var captured = List.copyOf(samples.values());
            var measured = view == null ? List.<RadioCollection.Latency>of() : latency.measurements(view);
            var batch = new RadioCollection.Batch(executionId, hostId, name, clock.millis(),
                List.copyOf(discovered.values()), captured, measured, withLogins(latest, targets), prepared.ixcAvailable(), prepared.activeLogins(), prepared.logins());
            progress.step("Sincronizando cadastros, status UP/DOWN, vínculos e históricos dos clientes.");
            progress.beginCommit().run();
            clients.persistCollection(batch);
            progress.step("Coleta e última atualização do AP gravadas.");
            var counts = new HashMap<String, Integer>();
            captured.forEach(sample -> counts.merge(sample.mac(), 1, Integer::sum));
            long complete = counts.values().stream().filter(count -> count == SAMPLES).count();
            boolean incompleteLatency = latencyFailure || (view != null && (view.failed()
                || view.results().stream().anyMatch(result -> result.target().warning() == null
                    && result.samples().stream().filter(point -> point.loss() != null).count() < SAMPLES)));
            if (incompleteLatency) progress.warn("Avaliação ICMP incompleta ou indisponível.");
            return targets.size() + " clientes identificados; " + counts.size() + " com leitura wireless; "
                + complete + " com 30 amostras; " + measured.size() + " com medição ICMP."
                + (!prepared.ixcAvailable() ? " Consulta ao IXC indisponível." : "")
                + (readFailure ? " Houve rodadas wireless sem leitura válida." : "")
                + (incompleteLatency ? " Avaliação de latência incompleta ou indisponível." : "");
        } finally {
            if (view != null) latency.stop(hostId, view.id(), owner);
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
