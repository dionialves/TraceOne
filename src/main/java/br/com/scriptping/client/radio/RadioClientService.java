package br.com.scriptping.client.radio;

import br.com.scriptping.accesspoint.AccessPointRepository;
import br.com.scriptping.ixc.IxcClient;
import br.com.scriptping.mikrotik.WirelessQuality;
import br.com.scriptping.zabbix.Host;
import br.com.scriptping.zabbix.ZabbixService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import java.util.function.Consumer;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
public class RadioClientService {
    public static final int HISTORY_PAGE_SIZE = 10;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final ZabbixService inventory;
    private final AccessPointRepository aps;
    private final IxcClient ixc;

    public RadioClientService(JdbcTemplate db, TransactionTemplate tx, ObjectMapper json,
                              ZabbixService inventory, AccessPointRepository aps, IxcClient ixc) {
        this.db = db;
        this.tx = tx;
        this.json = json;
        this.inventory = inventory;
        this.aps = aps;
        this.ixc = ixc;
    }

    public synchronized void persistCollection(RadioCollection.Batch batch) {
        persist(batch, false);
    }

    public synchronized void persistInventory(RadioCollection.Batch batch) {
        persist(batch, true);
    }

    private void persist(RadioCollection.Batch batch, boolean inventoryOnly) {
        var samplesByMac = new LinkedHashMap<String, List<RadioCollection.Sample>>();
        batch.samples().forEach(sample -> samplesByMac.computeIfAbsent(sample.mac(), mac -> new ArrayList<>()).add(sample));
        var testsByMac = new HashMap<String, RadioCollection.Latency>();
        batch.tests().forEach(test -> testsByMac.put(test.mac(), test));
        tx.executeWithoutResult(status -> {
            if (db.query("SELECT host_id FROM access_point WHERE host_id = ? FOR UPDATE",
                    (rs, n) -> rs.getString(1), batch.host()).isEmpty()) {
                throw new IllegalStateException("AP não cadastrado para gravar a coleta.");
            }
            if (one("SELECT id FROM radio_collection WHERE execution_id = ? AND host_id = ? LIMIT 1",
                    batch.id(), batch.host()) != null) return;
            Map<String, String> byMac = new HashMap<>();
            if (batch.ixcAvailable() && batch.activeLogins() != null) {
                var namesByMac = new HashMap<String, Set<String>>();
                for (var login : batch.directory()) {
                    String name = login.pppoe.strip();
                    if (!name.isEmpty()) namesByMac.computeIfAbsent(login.mac, key -> new HashSet<>()).add(name);
                }
                namesByMac.forEach((mac, names) -> {
                    if (names.size() == 1) byMac.put(mac, names.iterator().next());
                });
                reconcileDirectory(batch.activeLogins(), byMac);
            }
            var connected = connectedMacs(batch.snapshot());
            var observedIds = new HashSet<String>();
            for (var discovered : batch.discovered()) {
                String mac = discovered.mac();
                var samples = samplesByMac.getOrDefault(mac, List.of()).stream()
                    .sorted(Comparator.comparingLong(RadioCollection.Sample::at)).toList();
                var first = samples.isEmpty() ? discovered : samples.getFirst();
                var last = samples.isEmpty() ? discovered : samples.getLast();
                var names = discovered.observedLogins();
                String observedLogin = names.size() == 1 ? names.getFirst() : null;
                String clientId = identify(mac, observedLogin, batch.ixcAvailable(), batch.activeLogins(), first.at());
                observedIds.add(clientId);
                // The final valid wireless reading determines the operational status.
                // A disconnected client receives only the DOWN record below, even if earlier samples exist.
                if (!connected.contains(mac)) continue;
                if (inventoryOnly && one("SELECT id FROM radio_collection WHERE client_id = ? LIMIT 1", clientId) != null) {
                    // Preserve a confirmed recovery boundary even without a full set of measurements.
                    // Other inventory-only updates must not duplicate existing historical readings.
                    var current = one("SELECT status, status_at FROM radio_client WHERE id = ?", clientId);
                    if (!"DOWN".equals(current.get("status")) || (current.get("status_at") instanceof Number at
                            && at.longValue() > batch.snapshot().measuredAt())) continue;
                }
                var data = aggregate(samples);
                data.put("apName", batch.hostName());
                data.put("incomplete", samples.size() < 30);
                data.put("observedLogin", observedLogin);
                var test = testsByMac.get(mac);
                db.update("""
                    INSERT INTO radio_collection(id, execution_id, client_id, host_id, mac,
                        observed_from, observed_to, data, tested_at, icmp_data, status)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'UP')
                    """, id(), batch.id(), clientId, batch.host(), mac, first.at(), last.at(), encode(data),
                    test == null ? null : test.at(), test == null ? null : encode(test.data()));
            }
            updateStatus(batch, observedIds, connected);
            aps.wirelessObservation(batch.host(), batch.snapshot());
            aps.finishScheduledCollection(batch.host(), batch.touchedAt());
        });
    }

    /** Reconcile every existing client, not only those currently associated to an AP. */
    private void reconcileDirectory(Set<String> active, Map<String, String> byMac) {
        var existing = rows("SELECT id, provisional_mac, login FROM radio_client ORDER BY created_at, id");
        // Release inactive or reassigned bindings before attaching the current ERP identities.
        for (var row : existing) {
            String login = (String) row.get("login");
            String match = byMac.get(row.get("provisional_mac"));
            if (login != null && (!active.contains(login) || (match != null && !login.equals(match)))) {
                db.update("UPDATE radio_client SET login = NULL, login_manual = FALSE, future_login = NULL WHERE id = ?", row.get("id"));
            }
        }
        for (var row : existing) {
            String match = byMac.get(row.get("provisional_mac"));
            if (match == null || match.equals(row.get("login"))) continue;
            var current = one("SELECT id FROM radio_client WHERE id = ?", row.get("id"));
            if (current != null) {
                var linked = one("SELECT provisional_mac FROM radio_client WHERE login = ?", match);
                boolean replaceMac = linked != null && !match.equals(byMac.get(linked.get("provisional_mac")));
                attachLogin((String) row.get("id"), match, false, replaceMac);
            }
        }
    }

    private String identify(String mac, String login, boolean ixcAvailable, Set<String> active, long at) {
        db.update("""
            INSERT INTO radio_client(id, provisional_mac, created_at)
            VALUES (?, ?, ?) ON CONFLICT DO NOTHING
            """, id(), mac, at);
        String clientId = db.queryForObject(
            "SELECT id FROM radio_client WHERE provisional_mac = ? FOR UPDATE", String.class, mac);
        if (ixcAvailable) {
            if (login != null) return attachLogin(clientId, login, false, true);
            if (active == null) {
                // Compatibility with observations that have no authoritative active-login directory.
                db.update("UPDATE radio_client SET login = NULL, login_manual = FALSE WHERE id = ? AND login_manual = FALSE",
                    clientId);
            }
        }
        return clientId;
    }

    /** Retain the established login record and move the source history before deleting it. */
    private String attachLogin(String source, String login, boolean manual, boolean useSourceMac) {
        var other = one("SELECT * FROM radio_client WHERE login = ? AND id <> ? FOR UPDATE", login, source);
        if (other == null) {
            db.update("""
                UPDATE radio_client SET login = ?, login_manual = ?, future_login = NULL
                WHERE id = ? AND (login IS DISTINCT FROM CAST(? AS VARCHAR)
                    OR login_manual IS DISTINCT FROM CAST(? AS BOOLEAN) OR future_login IS NOT NULL)
                """, login, manual, source, login, manual);
            return source;
        }
        String target = (String) other.get("id");
        var sourceRow = one("SELECT * FROM radio_client WHERE id = ? FOR UPDATE", source);
        if (sourceRow == null) return target;
        db.update("UPDATE radio_collection SET client_id = ? WHERE client_id = ?", target, source);
        db.update("DELETE FROM radio_client WHERE id = ?", source);
        if (useSourceMac) {
            db.update("UPDATE radio_client SET provisional_mac = ?, login_manual = ?, future_login = NULL, status = ?, status_host = ?, status_at = ? WHERE id = ?",
                sourceRow.get("provisional_mac"), manual, sourceRow.get("status"), sourceRow.get("status_host"), sourceRow.get("status_at"), target);
        }
        return target;
    }

    private static Set<String> connectedMacs(br.com.scriptping.equipment.EquipmentProvider.Snapshot snapshot) {
        var connected = new HashSet<String>();
        for (var row : snapshot.rows()) {
            if ("disconnected".equals(row.get("connection-status"))) continue;
            try { connected.add(IxcClient.normalizeMac(row.get("mac-address"))); }
            catch (ResponseStatusException ignored) { }
        }
        return connected;
    }

    private void updateStatus(RadioCollection.Batch batch, Set<String> observedIds, Set<String> connected) {
        long at = batch.snapshot().measuredAt();
        for (var row : rows("SELECT id, provisional_mac, status_host FROM radio_client")) {
            String id = (String) row.get("id");
            boolean up = connected.contains(row.get("provisional_mac"));
            if (!up && !observedIds.contains(id) && !batch.host().equals(row.get("status_host"))) continue;
            int updated = db.update("""
                UPDATE radio_client SET status = ?, status_host = ?, status_at = ?
                WHERE id = ? AND (status_at IS NULL OR status_at <= ?)
                """, up ? "UP" : "DOWN", batch.host(), at, id, at);
            if (!up && updated > 0 && row.get("provisional_mac") != null) {
                db.update("""
                    INSERT INTO radio_collection(id, execution_id, client_id, host_id, mac,
                        observed_from, observed_to, data, status)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'DOWN')
                    """, id(), batch.id(), id, batch.host(), row.get("provisional_mac"), at, at,
                    encode(Map.of("apName", batch.hostName())));
            }
        }
    }

    private static String id() { return UUID.randomUUID().toString(); }
    private List<Map<String, Object>> rows(String sql, Object... args) {
        return db.query(sql, (rs, n) -> {
            var row = new LinkedHashMap<String, Object>();
            for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++)
                row.put(rs.getMetaData().getColumnLabel(i).toLowerCase(Locale.ROOT), rs.getObject(i));
            return row;
        }, args);
    }
    private Map<String, Object> one(String sql, Object... args) { return rows(sql, args).stream().findFirst().orElse(null); }
    private String encode(Object value) {
        try { return json.writeValueAsString(value); } catch (Exception e) { throw new IllegalStateException(e); }
    }
    private Map<String, Object> decode(Object value) {
        try { return json.readValue(value.toString(), new TypeReference<LinkedHashMap<String, Object>>() {}); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
    public Set<String> visibleHosts() {
        var result = new HashSet<String>(); inventory.hosts().forEach(h -> result.add(h.id())); return result;
    }
    static Double metric(Object value, boolean rate) {
        if (value == null) return null;
        var matcher = java.util.regex.Pattern.compile("^\\s*(-?\\d+(?:\\.\\d+)?)").matcher(value.toString());
        if (!matcher.find()) return null;
        double result = Double.parseDouble(matcher.group(1));
        if (rate) {
            String unit = value.toString().toLowerCase(Locale.ROOT);
            if (unit.contains("gbps")) result *= 1000;
            else if (unit.contains("kbps")) result /= 1000;
            else if (!unit.contains("mbps")) result /= 1_000_000;
        }
        return Double.isFinite(result) ? result : null;
    }
    private Map<String, Object> aggregate(List<RadioCollection.Sample> samples) {
        var result = new LinkedHashMap<String, Object>();
        var metrics = new LinkedHashMap<String, Object>();
        for (String key : List.of("signal", "signal-to-noise", "tx-ccq", "p-throughput", "tx-rate", "rx-rate")) {
            double sum = 0; int count = 0;
            for (var sample : samples) {
                var raw = sample.raw();
                // RouterOS p-throughput is kbps; PHY rates have explicit units or bps.
                Double n = key.equals("signal") ? WirelessQuality.signalDbm(raw)
                    : metric(raw.get(key), key.endsWith("-rate"));
                if (n == null || (!key.equals("signal") && n < 0)
                        || (key.equals("tx-ccq") && n > 100)) continue;
                if (key.equals("p-throughput")) n /= 1000;
                sum += n; count++;
            }
            var metric = new LinkedHashMap<String, Object>(); metric.put("mean", count == 0 ? null : sum / count); metric.put("count", count);
            metrics.put(key, metric);
        }
        result.put("metrics", metrics); result.put("sampleCount", samples.size());
        if (!samples.isEmpty()) copyDiagnosis(samples.getLast().raw(), samples.getLast().at(), result);
        for (var sample : samples) {
            var raw = sample.raw();
            for (String field : List.of("ip-address", "interface", "distance", "uptime", "radio-name"))
                if (raw.get(field) != null && !raw.get(field).toString().isBlank()) {
                    if (field.equals("distance") && (metric(raw.get(field), false) == null || metric(raw.get(field), false) < 0)) continue;
                    result.put(field, raw.get(field));
                }
        }
        return result;
    }
    private void copyDiagnosis(Map<String, String> raw, long at, Map<String, Object> data) {
        Double signalSeverity = metric(raw.get("signal-severity"), false);
        data.put("signalSeverity", signalSeverity != null && signalSeverity >= 0 && signalSeverity <= 3 ? signalSeverity.intValue() : null);
        // Preserve the AP's multifactor diagnosis, never infer it from historical signal averages.
        Double severity = metric(raw.get("quality-severity"), false);
        boolean valid = severity != null && severity >= 0 && severity <= 3 && severity == Math.floor(severity);
        data.put("connectionSeverity", valid ? severity.intValue() : null);
        var diagnosis = new LinkedHashMap<String, Object>();
        diagnosis.put("severity", valid ? severity.intValue() : null);
        diagnosis.put("label", raw.get("quality"));
        diagnosis.put("reason", raw.get("quality-primary-reason"));
        diagnosis.put("summary", raw.get("quality-summary"));
        diagnosis.put("at", at);
        data.put("connectionDiagnosis", diagnosis);
    }

    private Map<String, Object> collection(Map<String, Object> row) {
        row.put("data", decode(row.get("data")));
        Object icmp = row.remove("icmp_data");
        Object testedAt = row.remove("tested_at");
        if (icmp != null) row.put("latency", Map.of("tested_at", testedAt, "data", decode(icmp)));
        return row;
    }

    public synchronized int delete(List<String> ids) {
        if (ids == null || ids.isEmpty() || ids.size() > 50
                || ids.stream().anyMatch(id -> id == null || id.isBlank() || id.length() > 36)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Selecione de 1 a 50 clientes rádio.");
        }
        return tx.execute(status -> {
            int deleted = 0;
            for (String client : new LinkedHashSet<>(ids)) {
                deleted += db.update("DELETE FROM radio_client WHERE id = ?", client);
            }
            return deleted;
        });
    }

    public long historyCount(String client) {
        var visible = visibleHosts();
        if (visible.isEmpty()) return 0;
        return db.queryForObject("SELECT COUNT(*) FROM radio_collection WHERE client_id = ? AND host_id IN ("
            + placeholders(visible.size()) + ")", Long.class, historyParams(client, visible).toArray());
    }

    public List<Map<String, Object>> history(String client, int page) {
        return history(client, page, "observed", true);
    }

    public List<Map<String, Object>> history(String client, int page, String sort, boolean descending) {
        var visible = visibleHosts();
        if (visible.isEmpty()) return List.of();
        String sql = "SELECT * FROM radio_collection WHERE client_id = ? AND host_id IN ("
            + placeholders(visible.size()) + ") ORDER BY observed_to DESC, id DESC";
        var params = historyParams(client, visible);
        long offset = (long) Math.max(0, page) * HISTORY_PAGE_SIZE;
        if ("observed".equals(sort)) {
            if (!descending) sql = sql.replace("DESC", "ASC");
            params.add(HISTORY_PAGE_SIZE);
            params.add(offset);
            return rows(sql + " LIMIT ? OFFSET ?", params.toArray()).stream().map(this::collection).toList();
        }
        var results = rows(sql, params.toArray()).stream().map(this::collection).toList();
        if (Set.of("mac", "ap", "operational").contains(sort)) {
            Comparator<String> order = String.CASE_INSENSITIVE_ORDER;
            return historyPage(results, row -> historyText(row, sort), descending ? order.reversed() : order, offset);
        }
        Comparator<Double> order = descending ? Comparator.reverseOrder() : Comparator.naturalOrder();
        return historyPage(results, row -> historyNumber(row, sort), order, offset);
    }

    private static String placeholders(int count) {
        return String.join(",", Collections.nCopies(count, "?"));
    }

    private static List<Object> historyParams(String client, Set<String> visible) {
        var params = new ArrayList<Object>();
        params.add(client);
        params.addAll(visible);
        return params;
    }

    private record HistoryKey<T>(Map<String, Object> row, T key) {}

    private static <T> List<Map<String, Object>> historyPage(List<Map<String, Object>> rows,
            java.util.function.Function<Map<String, Object>, T> key, Comparator<T> order, long offset) {
        return rows.stream().map(row -> new HistoryKey<>(row, key.apply(row)))
            .sorted(Comparator.comparing(HistoryKey::key, Comparator.nullsLast(order)))
            .skip(offset).limit(HISTORY_PAGE_SIZE).map(HistoryKey::row).toList();
    }

    private String historyText(Map<String, Object> row, String sort) {
        Object text = switch (sort) {
            case "mac" -> row.get("mac");
            case "operational" -> row.get("status");
            default -> (row.get("data") instanceof Map<?, ?> data && data.containsKey("apName"))
                ? data.get("apName") : row.get("host_id");
        };
        return text == null || text.toString().isBlank() ? null : text.toString();
    }

    private Double historyNumber(Map<String, Object> row, String sort) {
        Map<?, ?> data = row.get("data") instanceof Map<?, ?> decoded ? decoded : decode(row.get("data"));
        Object value = switch (sort) {
            case "signal", "snr", "ccq" -> {
                String metric = switch (sort) {
                    case "snr" -> "signal-to-noise";
                    case "ccq" -> "tx-ccq";
                    default -> "signal";
                };
                yield data.get("metrics") instanceof Map<?, ?> metrics
                    && metrics.get(metric) instanceof Map<?, ?> stats ? stats.get("mean") : null;
            }
            case "status" -> data.get("connectionSeverity");
            case "latency", "loss" -> row.get("latency") instanceof Map<?, ?> latency
                && latency.get("data") instanceof Map<?, ?> stats ? stats.get(sort) : null;
            default -> row.get("observed_to");
        };
        return value instanceof Number number ? number.doubleValue() : null;
    }

    public List<Map<String, Object>> list() {
        var hosts = new HashMap<String, Host>();
        inventory.hosts().forEach(host -> hosts.put(host.id(), host));
        if (hosts.isEmpty()) return List.of();
        return rows("""
            WITH ranked AS (
                SELECT c.id,
                    MIN(c.observed_from) OVER (PARTITION BY c.client_id) AS first_at,
                    ROW_NUMBER() OVER (PARTITION BY c.client_id ORDER BY c.observed_to DESC, c.id DESC) AS rn
                FROM radio_collection c WHERE c.host_id IN (%s)
            )
            SELECT c.*, r.first_at, client.login, client.provisional_mac, client.future_login, client.created_at, client.status AS client_status, client.status_host
            FROM ranked r JOIN radio_collection c ON c.id = r.id
            JOIN radio_client client ON client.id = c.client_id
            WHERE r.rn = 1 ORDER BY client.login, client.provisional_mac
            """.formatted(placeholders(hosts.size())), hosts.keySet().toArray()).stream().map(row -> {
                var client = new LinkedHashMap<String, Object>();
                client.put("id", row.get("client_id"));
                for (String key : List.of("login", "provisional_mac", "future_login", "created_at", "status_host")) client.put(key, row.remove(key));
                client.put("status", row.remove("client_status"));
                if (!hosts.containsKey(client.get("status_host"))) {
                    client.put("status", null);
                    client.put("status_host", null);
                }
                client.put("observedFrom", row.remove("first_at"));
                client.put("latest", collection(row));
                var host = hosts.get(row.get("host_id"));
                client.put("groups", host.groups());
                client.put("apIp", host.ip());
                return (Map<String, Object>) client;
            }).toList();
    }

    public boolean erpConfigured() {
        return ixc.configured();
    }

    public synchronized void linkLogin(String id, String login, Consumer<String> progress) {
        String requestedLogin = login.strip();
        if (requestedLogin.isEmpty() || requestedLogin.length() > 255
                || requestedLogin.codePoints().anyMatch(Character::isISOControl)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Informe um login válido com até 255 caracteres.");
        }
        var client = one("SELECT provisional_mac, login, login_manual FROM radio_client WHERE id = ?", id);
        if (client == null || client.get("provisional_mac") == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Cadastro de cliente rádio não encontrado.");
        }
        checkClientAccess(id);
        ixc.validateActiveContractLogin(requestedLogin, progress);
        progress.accept("Salvando o vínculo no cadastro do cliente rádio.");
        tx.executeWithoutResult(status -> {
            db.query("SELECT id FROM radio_client WHERE id = ? FOR UPDATE", (rs, row) -> rs.getString(1), id);
            checkClientAccess(id);
            var current = one("SELECT login, login_manual FROM radio_client WHERE id = ?", id);
            if (current == null || !Objects.equals(current.get("login"), client.get("login"))
                    || !Objects.equals(current.get("login_manual"), client.get("login_manual"))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "O vínculo mudou. Reabra o cliente e tente novamente.");
            }
            var other = one("SELECT id FROM radio_client WHERE login = ? AND id <> ?", requestedLogin, id);
            if (other != null) {
                String otherId = (String) other.get("id");
                checkClientAccess(otherId);
                db.update("UPDATE radio_collection SET client_id = ? WHERE client_id = ?", id, otherId);
                db.update("DELETE FROM radio_client WHERE id = ?", otherId);
            }
            attachLogin(id, requestedLogin, true, true);
        });
    }

    private void checkClientAccess(String id) {
        var visible = visibleHosts();
        var hosts = rows("SELECT DISTINCT host_id FROM radio_collection WHERE client_id = ?", id);
        if (hosts.isEmpty() || hosts.stream().anyMatch(row -> !visible.contains(row.get("host_id")))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Sem acesso a todos os APs deste vínculo.");
        }
    }
}
