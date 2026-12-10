package br.com.scriptping.fiber;

import br.com.scriptping.hosts.HostRepository;
import br.com.scriptping.ixc.IxcClient;
import br.com.scriptping.hosts.ManagedHost;
import br.com.scriptping.datacom.DatacomOnuDiscovery;
import br.com.scriptping.digistar.DigistarOnuDiscovery;
import br.com.scriptping.vsolution.VsolutionOnuDiscovery;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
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
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(FiberInventory.class);
    private static final DateTimeFormatter READING_TIME = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")
        .withZone(ZoneId.of("America/Sao_Paulo"));
    public static final int HISTORY_PAGE_SIZE = 10;
    private static final String ONU_COLUMNS = """
        host_id, onu_index, mac, rx_dbm, description, pon, vlan, present,
        operational_state, serial_number, erp_login, last_read_at, id
        """;
    private final JdbcTemplate jdbc;
    private final IxcClient ixc;
    private final HostRepository hosts;
    private final DatacomOnuDiscovery datacom;
    private final DigistarOnuDiscovery digistar;
    private final VsolutionOnuDiscovery vsolution;
    private final TransactionTemplate transaction;
    private final Set<String> scanning = ConcurrentHashMap.newKeySet();

    public FiberInventory(JdbcTemplate jdbc, HostRepository hosts, DatacomOnuDiscovery datacom,
                          DigistarOnuDiscovery digistar, VsolutionOnuDiscovery vsolution,
                          TransactionTemplate transaction, IxcClient ixc) {
        this.jdbc = jdbc;
        this.ixc = ixc;
        this.hosts = hosts;
        this.datacom = datacom;
        this.digistar = digistar;
        this.vsolution = vsolution;
        this.transaction = transaction;
    }

    public record HostOption(String id, String name, String ip) {}
    public record Olt(String id, String name, String ip, Long lastScan, String scanLabel,
                      List<ManagedHost.Choice> groups, String manufacturer, String model,
                      long onus, long online, long offline, Integer ponCount, long activePons) {}
    public enum ConnectionQuality {
        NORMAL("Normal", "color:var(--success)"),
        ATTENTION("Atenção", "color:var(--warning)"),
        CRITICAL("Crítico", "color:var(--error)"),
        UNKNOWN("Sem informação", null);

        private static final BigDecimal ATTENTION_THRESHOLD = BigDecimal.valueOf(-25);
        private static final BigDecimal CRITICAL_THRESHOLD = BigDecimal.valueOf(-28);

        private final String label;
        private final String textStyle;

        ConnectionQuality(String label, String textStyle) {
            this.label = label;
            this.textStyle = textStyle;
        }

        public String label() { return label; }
        public String textStyle() { return textStyle; }

        static ConnectionQuality fromSignal(BigDecimal signal) {
            if (signal == null) return UNKNOWN;
            if (signal.compareTo(CRITICAL_THRESHOLD) <= 0) return CRITICAL;
            if (signal.compareTo(ATTENTION_THRESHOLD) <= 0) return ATTENTION;
            return NORMAL;
        }
    }

    public record Onu(String hostId, String index, String mac, BigDecimal signal, String description,
                      String pon, String vlan, boolean present, String operationalState, String serialNumber, String erpLogin,
                      Long lastReadAt, Long id) {
        public String operationalLabel() {
            return present && operationalState != null ? operationalState : "DESCONHECIDO";
        }

        public String operationalStyle() {
            return switch (operationalLabel()) {
                case "UP" -> "color:var(--success)";
                case "DOWN" -> "color:var(--error)";
                default -> "color:var(--muted)";
            };
        }

        public String ponPositionLabel() {
            if (pon == null || pon.isBlank()) return "—";
            String prefix = pon + ":";
            if (index == null || !index.startsWith(prefix)) return pon;
            String number = index.substring(prefix.length());
            return number.matches("[0-9]+") ? pon + " - " + number : pon;
        }

        public String loginOrMac(boolean showErpLogin) {
            if (showErpLogin && erpLogin != null && !erpLogin.isBlank()) return erpLogin;
            if (mac != null && !mac.isBlank()) return mac;
            return serialNumber == null || serialNumber.isBlank() ? index : serialNumber;
        }

        public ConnectionQuality connectionQuality() {
            return ConnectionQuality.fromSignal(present ? signal : null);
        }

        public String lastReadLabel() {
            return lastReadAt == null ? "—" : formatTime(lastReadAt);
        }
    }
    public record ScanResult(int found, int added, int updated) {}

    private Map<String, HostOption> hostOptions() {
        var options = new LinkedHashMap<String, HostOption>();
        for (var host : hosts.all()) {
            options.put(host.id(), new HostOption(host.id(), hostName(host), host.ip()));
        }
        return options;
    }

    public List<HostOption> candidates(List<Olt> olts) {
        var options = hostOptions();
        olts.forEach(olt -> options.remove(olt.id()));
        return List.copyOf(options.values());
    }

    public List<Olt> olts() {
        var byId = new HashMap<String, ManagedHost>();
        hosts.all().forEach(host -> byId.put(host.id(), host));
        return jdbc.query("""
            SELECT olt.host_id, olt.last_scan_at, auth.manufacturer, olt.model, olt.pon_count,
                   COALESCE(counts.onus, 0), COALESCE(counts.online, 0),
                   COALESCE(counts.offline, 0), COALESCE(olt.active_pon_count, counts.provisioned_pons, 0)
            FROM fiber_olt olt
            LEFT JOIN host_authentication auth ON auth.host_id = olt.host_id
            LEFT JOIN (
                SELECT host_id, COUNT(*) AS onus,
                       COUNT(CASE WHEN operational_state = 'UP' THEN 1 END) AS online,
                       COUNT(CASE WHEN operational_state = 'DOWN' THEN 1 END) AS offline,
                       COUNT(DISTINCT pon) AS provisioned_pons
                FROM fiber_onu WHERE present = TRUE GROUP BY host_id
            ) counts ON counts.host_id = olt.host_id
            """, (rs, row) -> {
            var host = byId.get(rs.getString(1));
            var at = rs.getObject(2, Long.class);
            return host == null ? null : new Olt(host.id(), hostName(host), host.ip(), at, formatTime(at),
                host.groups(), rs.getString(3), rs.getString(4), rs.getLong(6), rs.getLong(7),
                rs.getLong(8), rs.getObject(5, Integer.class), rs.getLong(9));
        }).stream().filter(Objects::nonNull).sorted(Comparator.comparing(Olt::name, String.CASE_INSENSITIVE_ORDER)).toList();
    }

    public record OltDetail(String id, String name, String ip, Long lastScan, String scanLabel, Integer ponCount,
                            String manufacturer, String model) {
        public Long onuCapacity() {
            return ponCount == null || ponCount <= 0 ? null : 128L * ponCount;
        }
    }

    public OltDetail olt(String id) {
        var host = hosts.require(id);
        return jdbc.query("""
            SELECT olt.last_scan_at, olt.pon_count, auth.manufacturer, olt.model
            FROM fiber_olt olt
            LEFT JOIN host_authentication auth ON auth.host_id = olt.host_id
            WHERE olt.host_id = ?
            """, (rs, row) -> {
            var at = rs.getObject(1, Long.class);
            return new OltDetail(id, hostName(host), host.ip(), at, formatTime(at),
                rs.getObject(2, Integer.class), rs.getString(3), rs.getString(4));
        }, id).stream().findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "OLT não encontrada."));
    }

    private static String hostName(ManagedHost host) {
        return host.visibleName() == null || host.visibleName().isBlank() ? host.hostname() : host.visibleName();
    }

    private static String formatTime(Long at) {
        if (at == null) return "Ainda não realizada";
        return READING_TIME.format(Instant.ofEpochMilli(at));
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

    static final String DELETE_BLOCKED_MESSAGE = "Não é possível excluir esta OLT porque ela tem ONUs vinculadas.";

    public boolean hasLinkedOnus(String id) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM fiber_onu WHERE host_id = ?)", Boolean.class, id));
    }

    public void delete(String id) {
        transaction.executeWithoutResult(status -> {
            // Scan persistence updates this same row before writing ONUs.
            if (jdbc.queryForList("SELECT host_id FROM fiber_olt WHERE host_id = ? FOR UPDATE", String.class, id).isEmpty()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "OLT não encontrada.");
            }
            if (hasLinkedOnus(id)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                    DELETE_BLOCKED_MESSAGE);
            }
            jdbc.update("DELETE FROM fiber_olt WHERE host_id = ?", id);
        });
    }

    public int deleteOnus(List<String> selection) {
        var keys = new TreeSet<>(selection);
        if (keys.isEmpty() || keys.size() > 50 || keys.stream().anyMatch(key ->
            !key.matches("[1-9][0-9]{0,18}") && (key.indexOf('/') < 1 || key.endsWith("/")))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Selecione de 1 a 50 ONUs.");
        }
        return transaction.execute(status -> {
            lockInventory();
            int deleted = 0;
            for (String key : keys) {
                int separator = key.indexOf('/');
                if (separator >= 0) {
                    var ids = position(key.substring(0, separator), key.substring(separator + 1));
                    if (ids.size() > 1) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT,
                            "A posição identifica mais de uma ONU. Atualize a lista e selecione a ONU novamente.");
                    }
                    if (!ids.isEmpty()) deleted += deleteOnu(ids.getFirst().id());
                } else {
                    try {
                        deleted += deleteOnu(Long.parseLong(key));
                    } catch (NumberFormatException ex) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Identificador de ONU inválido.");
                    }
                }
            }
            return deleted;
        });
    }

    private int deleteOnu(long id) {
        return jdbc.update("DELETE FROM fiber_onu WHERE id = ?", id);
    }

    private void lockInventory() {
        jdbc.queryForList("SELECT host_id FROM fiber_olt ORDER BY host_id FOR UPDATE");
    }

    public void linkLogin(long id, String requestedLogin, java.util.function.Consumer<String> progress) {
        String login = requestedLogin.strip();
        if (login.isEmpty() || login.length() > 255 || login.codePoints().anyMatch(Character::isISOControl)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Informe um login válido com até 255 caracteres.");
        }
        var onu = findById(id);
        ixc.validateActiveContractLogin(login, progress);
        progress.accept("Contrato ativo. Salvando o vínculo no TraceOne.");
        if (jdbc.update("""
            UPDATE fiber_onu SET erp_login = ?, erp_login_manual = TRUE
            WHERE id = ? AND erp_login IS NOT DISTINCT FROM CAST(? AS VARCHAR)
            """, login, id, onu.erpLogin()) == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "O cadastro da ONU mudou durante a validação. Atualize os dados e tente novamente.");
        }
    }

    public boolean erpConfigured() {
        return ixc.configured();
    }

    public List<Onu> clients() {
        return jdbc.query("SELECT " + ONU_COLUMNS + " FROM fiber_onu ORDER BY host_id, present DESC, onu_index",
            FiberInventory::mapOnu);
    }

    private static Onu mapOnu(ResultSet rs, int row) throws SQLException {
        return new Onu(rs.getString(1), rs.getString(2), rs.getString(3), rs.getBigDecimal(4),
            rs.getString(5), rs.getString(6), rs.getString(7), rs.getBoolean(8), rs.getString(9),
            rs.getString(10), rs.getString(11), rs.getObject(12, Long.class), rs.getLong(13));
    }

    public record OnuCollection(String collectedAt, String pon, String description, String vlan,
                                BigDecimal signal, String operationalState) {}

    public record ClientDetails(Onu onu, String oltName, String lastReadLabel,
                                List<OnuCollection> history, long total, long page) {
        public String getPonPositionLabel() {
            return onu.ponPositionLabel();
        }
    }

    public ClientDetails clientDetails(String hostId, String index, long requestedPage) {
        var onu = position(hostId, index).stream().findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ONU não encontrada."));
        return clientDetails(onu, requestedPage);
    }

    private List<Onu> position(String hostId, String index) {
        return jdbc.query("SELECT " + ONU_COLUMNS + """
             FROM fiber_onu WHERE host_id = ? AND onu_index = ?
             ORDER BY present DESC, last_read_at DESC NULLS LAST, id DESC
            """, FiberInventory::mapOnu, hostId, index);
    }

    public ClientDetails clientDetails(long id, long requestedPage) {
        return clientDetails(findById(id), requestedPage);
    }

    private Onu findById(long id) {
        return jdbc.query("SELECT " + ONU_COLUMNS + " FROM fiber_onu WHERE id = ?",
            FiberInventory::mapOnu, id).stream().findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ONU não encontrada."));
    }

    private ClientDetails clientDetails(Onu onu, long requestedPage) {
        long total = jdbc.queryForObject("SELECT COUNT(*) FROM fiber_onu_history WHERE onu_id = ?", Long.class, onu.id());
        long page = Math.clamp(requestedPage, 1, total == 0 ? 1 : (total - 1) / HISTORY_PAGE_SIZE + 1);
        var history = jdbc.query("""
            SELECT collected_at, pon, description, vlan, rx_dbm, operational_state
            FROM fiber_onu_history WHERE onu_id = ?
            ORDER BY collected_at DESC, id DESC LIMIT ? OFFSET ?
            """, (rs, row) -> new OnuCollection(formatTime(rs.getLong(1)), rs.getString(2), rs.getString(3),
                rs.getString(4), rs.getBigDecimal(5), rs.getString(6)), onu.id(), HISTORY_PAGE_SIZE, (page - 1) * HISTORY_PAGE_SIZE);
        return new ClientDetails(onu, hostName(hosts.require(onu.hostId())), onu.lastReadLabel(), history, total, page);
    }

    private static String normalizeIdentifier(String identifier) {
        if (identifier == null) return null;
        String normalized = identifier.trim().replace(":", "").replace("-", "").replace(".", "").toUpperCase(Locale.ROOT);
        return normalized.isEmpty() ? null : normalized;
    }

    public record OnuCounts(long total, long online, long offline) {
        public long unknown() { return total - online - offline; }
    }

    public record PonCounts(String name, OnuCounts counts) {}
    public record SignalCounts(long green, long blue, long orange, long red) {
        public long total() { return green + blue + orange + red; }
    }

    public record OltOnus(OnuCounts counts, List<PonCounts> ports, SignalCounts signals) {}

    public OltOnus oltOnus(String id) {
        var rows = jdbc.query("""
            SELECT olt.pon_ports, onu.onu_index, onu.mac, onu.rx_dbm, onu.description,
                   onu.pon, onu.vlan, onu.operational_state, onu.serial_number
            FROM fiber_olt olt
            LEFT JOIN fiber_onu onu ON onu.host_id = olt.host_id AND onu.present = TRUE
            WHERE olt.host_id = ? ORDER BY onu.onu_index
            """, (rs, row) -> new AbstractMap.SimpleImmutableEntry<>(rs.getString(1),
                rs.getString(2) == null ? null : new Onu(id, rs.getString(2), rs.getString(3),
                    rs.getBigDecimal(4), rs.getString(5), rs.getString(6), rs.getString(7),
                    true, rs.getString(8), rs.getString(9), null, null, null)), id);
        Comparator<String> portPartOrder = Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder());
        var ports = new TreeMap<String, List<Onu>>(
            (left, right) -> Arrays.compare(left.split("/"), right.split("/"), portPartOrder));
        if (!rows.isEmpty() && rows.getFirst().getKey() != null && !rows.getFirst().getKey().isBlank()) {
            for (String port : rows.getFirst().getKey().split(",")) ports.put(port, new ArrayList<>());
        }
        var onus = rows.stream().map(Map.Entry::getValue).filter(Objects::nonNull).toList();
        for (var onu : onus) {
            String port = onu.pon() == null || onu.pon().isBlank() ? "Sem PON identificada" : onu.pon();
            ports.computeIfAbsent(port, key -> new ArrayList<>()).add(onu);
        }
        return new OltOnus(countOnus(onus), ports.entrySet().stream()
            .map(port -> new PonCounts(port.getKey(), countOnus(port.getValue()))).toList(),
            countSignals(onus));
    }

    private static SignalCounts countSignals(List<Onu> onus) {
        var blueThreshold = BigDecimal.valueOf(-17);
        var orangeThreshold = BigDecimal.valueOf(-25);
        var redThreshold = BigDecimal.valueOf(-28);
        long green = 0;
        long blue = 0;
        long orange = 0;
        long red = 0;
        for (var onu : onus) {
            var signal = onu.signal();
            if (signal == null || signal.signum() > 0) continue;
            if (signal.compareTo(blueThreshold) > 0) green++;
            else if (signal.compareTo(orangeThreshold) > 0) blue++;
            else if (signal.compareTo(redThreshold) > 0) orange++;
            else red++;
        }
        return new SignalCounts(green, blue, orange, red);
    }

    private static OnuCounts countOnus(List<Onu> onus) {
        return new OnuCounts(onus.size(), onus.stream().filter(onu -> "UP".equals(onu.operationalState())).count(),
            onus.stream().filter(onu -> "DOWN".equals(onu.operationalState())).count());
    }

    public ScanResult scan(String id) {
        olt(id);
        if (!scanning.add(id)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Já existe um escaneamento em andamento nesta OLT.");
        }
        try {
            var credentials = hosts.credentials(id);
            String manufacturer = credentials == null ? "" : Objects.toString(credentials.manufacturer(), "");
            var reading = switch (manufacturer.toLowerCase(Locale.ROOT)) {
                case "datacom" -> datacom.discover(id);
                case "digistar" -> digistar.discover(id, credentials);
                case "v-solution" -> vsolution.discover(id, credentials);
                default -> throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Configure Datacom, Digistar ou V-Solution e valide o acesso nas configurações do host.");
            };
            long readAt = System.currentTimeMillis();
            var logins = fiberLogins(id, reading.onus());
            var readings = reading.onus().stream()
                .map(onu -> new Onu(id, onu.index(), onu.mac(), onu.rx(), onu.description(), onu.pon(), onu.vlan(), true, onu.operationalState(), onu.serialNumber(), erpLogin(logins, onu), readAt, null))
                .toList();
            try {
                return transaction.execute(status -> save(id, readings, reading, logins != null, readAt));
            } catch (DataAccessException | TransactionException ex) {
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "A consulta da OLT terminou, mas ocorreu um erro ao salvar as ONUs no banco de dados.", ex);
            }
        } finally {
            scanning.remove(id);
        }
    }

    private Map<String, String> fiberLogins(String id, List<ScannedOnu> onus) {
        if (!erpConfigured()) return Map.of();
        var identifiers = new HashSet<String>();
        for (var onu : onus) {
            String mac = IxcClient.normalizeFiberIdentifier(onu.mac());
            String serial = IxcClient.normalizeFiberIdentifier(onu.serialNumber());
            if (mac != null) identifiers.add(mac);
            if (serial != null) identifiers.add(serial);
        }
        if (identifiers.isEmpty()) return Map.of();
        try {
            return ixc.findFiberLogins(identifiers);
        } catch (ResponseStatusException ex) {
            LOG.warn("Falha ao consultar os logins de fibra no IXC para a OLT {}: {}", id, ex.getReason());
            return null;
        }
    }

    private static String erpLogin(Map<String, String> logins, ScannedOnu onu) {
        if (logins == null) return null;
        String mac = IxcClient.normalizeFiberIdentifier(onu.mac());
        String serial = IxcClient.normalizeFiberIdentifier(onu.serialNumber());
        String macLogin = mac == null ? null : logins.get(mac);
        String serialLogin = serial == null ? null : logins.get(serial);
        return macLogin != null ? macLogin : serialLogin;
    }

    private ScanResult save(String id, List<Onu> readings, OltReading reading, boolean erpLookupSucceeded, long readAt) {
        var macs = new HashSet<String>();
        for (var onu : readings) {
            String mac = normalizeIdentifier(onu.mac());
            if (mac != null && !macs.add(mac)) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "A OLT retornou o mesmo MAC em mais de uma posição: " + mac + ".");
            }
        }
        lockInventory();
        if (jdbc.update("""
            UPDATE fiber_olt SET last_scan_at = ?, model = COALESCE(?, model), pon_count = ?, active_pon_count = ?, pon_ports = ?
            WHERE host_id = ?
            """, readAt, reading.model(), reading.ponCount(), reading.activePons(), String.join(",", reading.ports()), id) == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "OLT não encontrada.");
        }
        jdbc.update("""
            UPDATE fiber_onu SET present = FALSE, operational_state = NULL WHERE host_id = ? AND present = TRUE
            """, id);
        int added = 0;
        int updated = 0;
        for (var onu : readings) {
            String macKey = normalizeIdentifier(onu.mac());
            String serialKey = normalizeIdentifier(onu.serialNumber());
            Onu existing = findOnu(onu, macKey);
            if (existing == null) {
                jdbc.update("""
                    INSERT INTO fiber_onu(host_id, onu_index, mac, mac_key, rx_dbm, description, pon, vlan,
                        present, operational_state, serial_number, serial_key, erp_login, last_read_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, TRUE, ?, ?, ?, ?, ?)
                    """, id, onu.index(), onu.mac(), macKey, onu.signal(), onu.description(), onu.pon(), onu.vlan(),
                    onu.operationalState(), onu.serialNumber(), serialKey, onu.erpLogin(), readAt);
                added++;
            } else if (existing.lastReadAt() == null || existing.lastReadAt() <= readAt) {
                String mac = macKey == null ? existing.mac() : onu.mac();
                jdbc.update("""
                    UPDATE fiber_onu SET host_id = ?, onu_index = ?, mac = ?, mac_key = ?, rx_dbm = ?,
                        description = ?, pon = ?, vlan = ?, present = TRUE, operational_state = ?,
                        serial_number = ?, serial_key = ?,
                        erp_login = CASE WHEN ? = FALSE THEN erp_login
                            WHEN CAST(? AS VARCHAR) IS NULL AND erp_login_manual THEN erp_login ELSE ? END,
                        erp_login_manual = CASE WHEN ? = TRUE AND CAST(? AS VARCHAR) IS NOT NULL
                            THEN FALSE ELSE erp_login_manual END,
                        last_read_at = ?
                    WHERE id = ?
                    """, id, onu.index(), mac, normalizeIdentifier(mac), onu.signal(), onu.description(), onu.pon(),
                    onu.vlan(), onu.operationalState(), onu.serialNumber(), serialKey,
                    erpLookupSucceeded, onu.erpLogin(), onu.erpLogin(), erpLookupSucceeded, onu.erpLogin(), readAt,
                    existing.id());
                updated++;
            }
        }
        jdbc.update("""
            INSERT INTO fiber_onu_history(onu_id, host_id, onu_index, collected_at, mac, serial_number, description,
                pon, vlan, rx_dbm, operational_state)
            SELECT id, host_id, onu_index, last_read_at, mac_key, serial_key,
                description, pon, vlan, rx_dbm, operational_state
            FROM fiber_onu WHERE host_id = ? AND present = TRUE AND last_read_at = ?
            """, id, readAt);
        return new ScanResult(readings.size(), added, updated);
    }

    private Onu findOnu(Onu reading, String macKey) {
        if (macKey != null) {
            var matches = jdbc.query("SELECT " + ONU_COLUMNS + " FROM fiber_onu WHERE mac_key = ?",
                FiberInventory::mapOnu, macKey);
            if (!matches.isEmpty()) return matches.getFirst();
        }
        String serial = normalizeIdentifier(reading.serialNumber());
        if (serial != null) {
            var matches = jdbc.query("SELECT " + ONU_COLUMNS + """
                 FROM fiber_onu
                 WHERE serial_key = ?
                   AND (CAST(? AS VARCHAR) IS NULL OR mac_key IS NULL)
                """, FiberInventory::mapOnu, serial, macKey);
            return matches.size() == 1 ? matches.getFirst() : null;
        }
        if (macKey != null) return null;
        return position(reading.hostId(), reading.index()).stream()
            .filter(onu -> normalizeIdentifier(onu.mac()) == null && normalizeIdentifier(onu.serialNumber()) == null)
            .findFirst().orElse(null);
    }
}
