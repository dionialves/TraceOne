package br.com.scriptping.accesspoint;

import br.com.scriptping.equipment.EquipmentProvider;
import br.com.scriptping.zabbix.Host;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AccessPointRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    public AccessPointRepository(JdbcTemplate jdbc, ObjectMapper json) { this.jdbc = jdbc; this.json = json; }
    public record AccessPoint(String hostId, String name, String ip, String manufacturer, String model,
        Integer connectedClients, Long lastCollectedAt) {}
    public List<AccessPoint> all() {
        return jdbc.query("""
            SELECT host_id, host_name, ip_address, manufacturer, model, connected_clients, last_collected_at
            FROM access_point ORDER BY LOWER(host_name), host_id
            """, (rs, n) ->
            new AccessPoint(rs.getString("host_id"), rs.getString("host_name"), rs.getString("ip_address"),
                rs.getString("manufacturer"), rs.getString("model"), (Integer) rs.getObject("connected_clients"),
                rs.getObject("last_collected_at") == null ? null : rs.getLong("last_collected_at")));
    }
    public record RefreshSummary(Integer connectedClients, Long lastCollectedAt) {}
    public RefreshSummary refreshSummary(String id) {
        return jdbc.query("SELECT connected_clients, last_collected_at FROM access_point WHERE host_id = ?",
            (rs, n) -> new RefreshSummary((Integer) rs.getObject("connected_clients"),
                rs.getObject("last_collected_at") == null ? null : rs.getLong("last_collected_at")), id)
            .stream().findFirst().orElse(new RefreshSummary(null, null));
    }
    public boolean contains(String id) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM access_point WHERE host_id = ?", Integer.class, id) > 0;
    }
    public void add(Host host) {
        if (contains(host.id())) return;
        jdbc.update("INSERT INTO access_point(host_id, host_name, ip_address, manufacturer, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
            host.id(), host.name(), host.ip(), null, System.currentTimeMillis(), System.currentTimeMillis());
    }
    public void refresh(Host host) {
        jdbc.update("UPDATE access_point SET host_name = ?, ip_address = ?, updated_at = ? WHERE host_id = ? AND (host_name <> ? OR COALESCE(ip_address, '') <> COALESCE(?, ''))",
            host.name(), host.ip(), System.currentTimeMillis(), host.id(), host.name(), host.ip());
    }
    public void finishScheduledCollection(String id, long at) {
        jdbc.update("""
            UPDATE access_point SET last_collected_at = ?, updated_at = ?
            WHERE host_id = ? AND (last_collected_at IS NULL OR last_collected_at < ?)
            """, at, System.currentTimeMillis(), id, at);
    }

    public void wirelessObservation(String id, EquipmentProvider.Snapshot snapshot) {
        long at = snapshot.measuredAt();
        int clients = (int) snapshot.rows().stream()
            .filter(row -> !"disconnected".equals(row.get("connection-status"))).count();
        try {
            jdbc.update("""
                UPDATE access_point SET wireless_rows = ?, wireless_measured_at = ?, connected_clients = ?,
                    updated_at = ?
                WHERE host_id = ? AND (wireless_measured_at IS NULL OR wireless_measured_at < ?)
                """, json.writeValueAsString(snapshot.rows()), at, clients, System.currentTimeMillis(), id, at);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Não foi possível registrar a leitura wireless.", e);
        }
    }
    public void sectionObservation(String id, String section, EquipmentProvider.Snapshot snapshot) {
        String column = switch (section) {
            case "overview" -> "overview_snapshot";
            case "interfaces" -> "interfaces_snapshot";
            default -> throw new IllegalArgumentException("Seção do AP inválida.");
        };
        long at = snapshot.measuredAt();
        String measuredAt = column + "_at";
        String model = section.equals("overview") && !snapshot.rows().isEmpty()
            ? snapshot.rows().getFirst().get("board-name") : null;
        try {
            jdbc.update("""
                UPDATE access_point SET %s = ?, %s = ?, model = COALESCE(?, model),
                    updated_at = ?
                WHERE host_id = ? AND (%s IS NULL OR %s < ?)
                """.formatted(column, measuredAt, measuredAt, measuredAt),
                json.writeValueAsString(snapshot.rows()), at, model, System.currentTimeMillis(), id, at);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Não foi possível registrar a leitura do AP.", e);
        }
    }

    public record LatestReadings(EquipmentProvider.Snapshot overview, EquipmentProvider.Snapshot interfaces,
        EquipmentProvider.Snapshot wireless, String model, Integer connectedClients) {}

    public LatestReadings latestReadings(String id) {
        return jdbc.query("""
            SELECT overview_snapshot, overview_snapshot_at, interfaces_snapshot, interfaces_snapshot_at,
                wireless_rows, wireless_measured_at, model, connected_clients FROM access_point WHERE host_id = ?
            """, (rs, n) -> new LatestReadings(
                snapshot(rs.getString("overview_snapshot"), rs.getLong("overview_snapshot_at")),
                snapshot(rs.getString("interfaces_snapshot"), rs.getLong("interfaces_snapshot_at")),
                snapshot(rs.getString("wireless_rows"), rs.getLong("wireless_measured_at")),
                rs.getString("model"), (Integer) rs.getObject("connected_clients")), id)
            .stream().findFirst().orElse(new LatestReadings(null, null, null, null, null));
    }

    public record RegisteredClient(String mac, String login) {}
    public List<RegisteredClient> registeredClients(String id) {
        return jdbc.query("""
            SELECT provisional_mac, login FROM radio_client WHERE status_host = ?
            ORDER BY login, provisional_mac
            """, (rs, n) -> new RegisteredClient(rs.getString("provisional_mac"), rs.getString("login")), id);
    }

    /** Current AP membership comes from the client registration, not the old AP snapshot. */
    public EquipmentProvider.Snapshot registeredWireless(String id) {
        var rows = jdbc.<Map<String, String>>query("""
            SELECT client.provisional_mac, client.login, client.status,
                history.status AS history_status, history.observed_to, history.mac AS history_mac, history.data
            FROM radio_client client
            LEFT JOIN radio_collection history ON history.id = (
                SELECT c.id FROM radio_collection c WHERE c.client_id = client.id AND c.host_id = ?
                ORDER BY c.observed_to DESC, c.id DESC LIMIT 1
            )
            WHERE client.status_host = ?
            ORDER BY client.login, client.provisional_mac
            """, (rs, n) -> {
                var row = new LinkedHashMap<String, String>();
                row.put("mac-address", rs.getString("provisional_mac"));
                put(row, "recorded-login", rs.getString("login"));
                String status = Objects.requireNonNullElse(rs.getString("status"),
                    Objects.requireNonNullElse(rs.getString("history_status"), ""));
                row.put("connection-status", switch (status) {
                    case "UP" -> "connected";
                    case "DOWN" -> "disconnected";
                    default -> "unknown";
                });
                put(row, "observed-at", rs.getString("observed_to"));
                // Do not show measurements from a DOWN collection or a replaced radio.
                String raw = rs.getString("data");
                if (raw != null && !"DOWN".equals(status) && !"DOWN".equals(rs.getString("history_status"))
                        && Objects.equals(rs.getString("provisional_mac"), rs.getString("history_mac"))) {
                    try {
                        var data = json.readTree(raw);
                        for (String key : List.of("interface", "distance", "uptime", "radio-name", "ip-address"))
                            put(row, key, data.path(key).asText(null));
                        var metrics = data.path("metrics");
                        for (String key : List.of("signal", "signal-to-noise", "tx-ccq", "tx-rate", "rx-rate")) {
                            var mean = metrics.path(key).path("mean");
                            if (mean.isNumber()) put(row, "avg-" + key, mean.asText());
                        }
                        var throughput = metrics.path("p-throughput").path("mean");
                        if (throughput.isNumber()) put(row, "p-throughput", Double.toString(throughput.asDouble() * 1000));
                        put(row, "signal-severity", data.path("signalSeverity").asText(null));
                        var diagnosis = data.path("connectionDiagnosis");
                        put(row, "quality-severity", diagnosis.path("severity").asText(null));
                        put(row, "quality", diagnosis.path("label").asText(null));
                        put(row, "quality-primary-reason", diagnosis.path("reason").asText(null));
                        put(row, "quality-summary", diagnosis.path("summary").asText(null));
                    } catch (JsonProcessingException e) {
                        throw new IllegalStateException("Não foi possível ler o histórico do cliente rádio.", e);
                    }
                }
                return row;
            }, id, id);
        long at = rows.stream().map(row -> row.get("observed-at")).filter(Objects::nonNull)
            .mapToLong(Long::parseLong).max().orElse(0);
        return new EquipmentProvider.Snapshot(at, rows, null);
    }

    private static void put(Map<String, String> row, String key, String value) {
        if (value != null && !value.isBlank()) row.put(key, value);
    }

    private EquipmentProvider.Snapshot snapshot(String raw, long at) {
        if (raw == null) return null;
        try {
            List<Map<String, String>> rows = json.readValue(raw, new TypeReference<>() {});
            return new EquipmentProvider.Snapshot(at, rows, null);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Não foi possível ler a coleta registrada do AP.", e);
        }
    }
    public void delete(String id) { jdbc.update("DELETE FROM access_point WHERE host_id=?", id); }
}
