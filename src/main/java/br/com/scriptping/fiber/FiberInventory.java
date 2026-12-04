package br.com.scriptping.fiber;

import br.com.scriptping.hosts.HostRepository;
import br.com.scriptping.datacom.DatacomOnuDiscovery;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
public class FiberInventory {
    private final JdbcTemplate jdbc;
    private final HostRepository hosts;
    private final DatacomOnuDiscovery discovery;
    private final TransactionTemplate transaction;
    private final Set<String> scanning = ConcurrentHashMap.newKeySet();

    public FiberInventory(JdbcTemplate jdbc, HostRepository hosts, DatacomOnuDiscovery discovery,
                          TransactionTemplate transaction) {
        this.jdbc = jdbc;
        this.hosts = hosts;
        this.discovery = discovery;
        this.transaction = transaction;
    }

    public record HostOption(String id, String name, String ip) {}
    public record Olt(String id, String name, String ip, Long lastScan, String scanLabel) {}
    public record Onu(String hostId, String index, String mac, BigDecimal signal, String description,
                      String pon, String vlan, boolean present, String operationalState, String serialNumber) {}
    public record ScanResult(int found, int added, int updated) {}

    private Map<String, HostOption> hostOptions() {
        var options = new LinkedHashMap<String, HostOption>();
        for (var host : hosts.all()) {
            String name = host.visibleName() == null || host.visibleName().isBlank()
                ? host.hostname() : host.visibleName();
            options.put(host.id(), new HostOption(host.id(), name, host.ip()));
        }
        return options;
    }

    public List<HostOption> candidates(List<Olt> olts) {
        var options = hostOptions();
        olts.forEach(olt -> options.remove(olt.id()));
        return List.copyOf(options.values());
    }

    public List<Olt> olts() {
        var options = hostOptions();
        return jdbc.query("SELECT host_id, last_scan_at FROM fiber_olt ORDER BY host_id", (rs, row) -> {
            var host = options.get(rs.getString(1));
            var at = rs.getObject(2, Long.class);
            return host == null ? null : new Olt(host.id(), host.name(), host.ip(), at, formatTime(at));
        }).stream().filter(Objects::nonNull).sorted(Comparator.comparing(Olt::name, String.CASE_INSENSITIVE_ORDER)).toList();
    }

    public Olt olt(String id) {
        var host = hosts.require(id);
        return jdbc.query("SELECT last_scan_at FROM fiber_olt WHERE host_id = ?", (rs, row) -> {
            var at = rs.getObject(1, Long.class);
            String name = host.visibleName() == null || host.visibleName().isBlank()
                ? host.hostname() : host.visibleName();
            return new Olt(id, name, host.ip(), at, formatTime(at));
        }, id).stream().findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "OLT não encontrada."));
    }

    private static String formatTime(Long at) {
        if (at == null) return "Ainda não realizada";
        return java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")
            .withZone(java.time.ZoneId.of("America/Sao_Paulo")).format(java.time.Instant.ofEpochMilli(at));
    }

    public int register(List<String> ids) {
        var selected = new TreeSet<>(ids);
        var options = hostOptions();
        if (selected.isEmpty() || !options.keySet().containsAll(selected)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Selecione hosts cadastrados.");
        }
        return transaction.execute(status -> {
            int added = 0;
            for (String id : selected) {
                jdbc.queryForObject("SELECT host_id FROM app_host WHERE host_id = ? FOR UPDATE", String.class, id);
                added += jdbc.update("""
                    INSERT INTO fiber_olt(host_id) SELECT host_id FROM app_host
                    WHERE host_id = ? AND NOT EXISTS (SELECT 1 FROM fiber_olt WHERE host_id = ?)
                    """, id, id);
            }
            return added;
        });
    }

    public List<Onu> clients() {
        return jdbc.query("""
            SELECT host_id, onu_index, mac, rx_dbm, description, pon, vlan, present, operational_state, serial_number
            FROM fiber_onu ORDER BY host_id, present DESC, onu_index
            """, (rs, row) -> new Onu(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getBigDecimal(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getBoolean(8), rs.getString(9), rs.getString(10)));
    }

    public ScanResult scan(String id) {
        olt(id);
        if (!scanning.add(id)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Já existe um escaneamento em andamento nesta OLT.");
        }
        try {
            var readings = discovery.discover(id).stream()
                .map(onu -> new Onu(id, onu.index(), onu.mac(), onu.rx(), onu.description(), onu.pon(), onu.vlan(), true, onu.operationalState(), onu.serialNumber()))
                .toList();
            if (readings.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Nenhuma ONU provisionada foi encontrada via SSH. Os dados anteriores foram preservados.");
            }
            try {
                return transaction.execute(status -> save(id, readings));
            } catch (DataAccessException | TransactionException ex) {
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "A consulta SSH terminou, mas ocorreu um erro ao salvar as ONUs no banco de dados.", ex);
            }
        } finally {
            scanning.remove(id);
        }
    }

    private ScanResult save(String id, List<Onu> readings) {
        if (jdbc.update("UPDATE fiber_olt SET last_scan_at = ? WHERE host_id = ?", System.currentTimeMillis(), id) == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "OLT não encontrada.");
        }
        jdbc.update("UPDATE fiber_onu SET present = FALSE, operational_state = NULL WHERE host_id = ? AND present = TRUE", id);
        int updated = 0;
        for (var onu : readings) {
            int count = jdbc.update("""
                UPDATE fiber_onu SET mac = ?, rx_dbm = ?, description = ?, pon = ?, vlan = ?, present = TRUE, operational_state = ?, serial_number = ?
                WHERE host_id = ? AND onu_index = ?
                """, onu.mac(), onu.signal(), onu.description(), onu.pon(), onu.vlan(), onu.operationalState(), onu.serialNumber(), id, onu.index());
            if (count == 0) {
                jdbc.update("""
                    INSERT INTO fiber_onu(host_id, onu_index, mac, rx_dbm, description, pon, vlan, present, operational_state, serial_number)
                    VALUES (?, ?, ?, ?, ?, ?, ?, TRUE, ?, ?)
                    """, id, onu.index(), onu.mac(), onu.signal(), onu.description(), onu.pon(), onu.vlan(), onu.operationalState(), onu.serialNumber());
            }
            updated += count;
        }
        return new ScanResult(readings.size(), readings.size() - updated, updated);
    }

}
