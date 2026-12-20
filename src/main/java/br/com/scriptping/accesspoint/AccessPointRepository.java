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
