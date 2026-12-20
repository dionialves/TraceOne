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
import java.util.function.Consumer;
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
    public static final int VSOLUTION_DESCRIPTION_LIMIT = 16;
    private static final String ONU_COLUMNS = """
        host_id, onu_index, mac, rx_dbm, description, pon, vlan, present,
        operational_state, serial_number, erp_login, last_read_at, id, gem_port, service_port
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
                      Long lastReadAt, Long id, String gemPort, String servicePort) {
        public Onu(String hostId, String index, String mac, BigDecimal signal, String description,
                   String pon, String vlan, boolean present, String operationalState, String serialNumber,
                   String erpLogin, Long lastReadAt, Long id) {
            this(hostId, index, mac, signal, description, pon, vlan, present, operationalState, serialNumber,
                erpLogin, lastReadAt, id, null, null);
        }

        public String operationalLabel() {
            return present && operationalState != null ? operationalState : "—";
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

        public boolean descriptionDiffers(String manufacturer) {
            String target = targetDescription(manufacturer);
            return target != null && !target.equals(description);
        }

        public boolean canAdjustDescription(String manufacturer) {
            return present && ("Datacom".equalsIgnoreCase(manufacturer) || "V-Solution".equalsIgnoreCase(manufacturer))
                && descriptionDiffers(manufacturer);
        }

        public String targetDescription(String manufacturer) {
            if (erpLogin == null || erpLogin.isBlank()) return null;
            if ("v-solution".equalsIgnoreCase(manufacturer)) {
                return erpLogin.substring(0, Math.min(erpLogin.length(), VSOLUTION_DESCRIPTION_LIMIT));
            }
            return erpLogin;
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

    public void authorizeOnu(long id, String name, Integer number, String mac, String pon, Integer vlan,
                             Integer servicePort, Integer gemPort, java.util.function.Consumer<String> progress,
                             Runnable checkCancellation) {
        String serial = normalizeIdentifier(mac);
        if (vlan == null || vlan < 1 || vlan > 4094 || pon == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Informe a PON e uma VLAN de 1 a 4094.");
        }

        String hostId = findById(id).hostId();
        if (!scanning.add(hostId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A OLT está ocupada com outra operação. Tente novamente.");
        }
        try {
            var onu = findById(id);
            var credentials = hosts.credentials(hostId);
            String manufacturer = credentials == null ? "" : Objects.toString(credentials.manufacturer(), "");
            boolean epon = "V-Solution".equalsIgnoreCase(manufacturer);
            boolean digistarOlt = "Digistar".equalsIgnoreCase(manufacturer);
            if (!epon && !digistarOlt && !"Datacom".equalsIgnoreCase(manufacturer)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "A autorização está disponível para OLTs Datacom, Digistar e V-Solution.");
            }
            String selected;
            String hardwareMac;
            String configuredGemPort = null;
            String configuredServicePort = null;
            boolean resetOpticalReading = true;
            if (digistarOlt) {
                if (!pon.matches("[0-9]{1,3}") || serial == null || !serial.matches("[A-Z0-9]{8,64}")
                    || (number != null && (number < 1 || number > 128)) || (gemPort != null && gemPort < DigistarOnuDiscovery.MIN_GEM_PORT)) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Informe PON numérica e MAC ou serial GPON. Se preenchidos, use número da ONU entre 1 e 128 e GEM Port a partir de 501.");
                }
                pon = Integer.toString(Integer.parseInt(pon));
                var result = digistar.authorizeOnu(hostId, credentials, pon, number, serial, gemPort, vlan, progress);
                selected = Integer.toString(result.number());
                configuredGemPort = result.gemPort();
                resetOpticalReading = result.changed() || !onu.index().equals(pon + ":" + selected)
                    || !serial.equals(normalizeIdentifier(onu.serialNumber()));
                hardwareMac = serial.equals(normalizeIdentifier(onu.serialNumber())) ? onu.mac() : null;
                name = onu.description();
            } else {
                if (name == null || !name.matches("[a-zA-Z0-9@._+-]{1,64}")
                    || serial == null || !serial.matches("[A-Z0-9]{12}")
                    || !pon.matches(epon ? "[0-9]{1,3}/[0-9]{1,3}" : "[0-9]{1,3}/[0-9]{1,3}/[0-9]{1,3}")
                    || (number != null && (number < 0 || number > 9999)) || (servicePort != null && servicePort < 1)
                    || (epon && (!serial.matches("[0-9A-F]{12}") || name.length() > VSOLUTION_DESCRIPTION_LIMIT))) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        epon ? "Informe uma porta EPON, um MAC válido e uma descrição de até 16 caracteres."
                             : "Informe nome, serial GPON ou MAC e uma porta GPON válida. Confira os IDs preenchidos.");
                }
                hardwareMac = epon ? HexFormat.ofDelimiter(":").formatHex(HexFormat.of().parseHex(serial))
                    : serial.equals(normalizeIdentifier(onu.serialNumber())) ? onu.mac() : null;
                if (epon) {
                    selected = vsolution.authorizeOnu(hostId, credentials, pon, hardwareMac, name, vlan, progress, checkCancellation);
                } else {
                    var result = datacom.authorizeOnu(hostId, credentials, pon, number, name, serial, vlan, servicePort, progress);
                    selected = Integer.toString(result.number());
                    configuredServicePort = result.servicePort();
                }
            }
            String index = pon + ":" + selected;
            String gponSerial = epon ? null : serial;
            int changed = jdbc.update("""
                UPDATE fiber_onu
                SET onu_index = ?, pon = ?, description = ?, vlan = ?, gem_port = ?, service_port = ?,
                    operational_state = CASE WHEN ? THEN NULL ELSE operational_state END,
                    state_reset_at = CASE WHEN ? THEN ? ELSE state_reset_at END,
                    rx_dbm = CASE WHEN ? THEN NULL ELSE rx_dbm END,
                    serial_number = ?, serial_key = ?, mac = ?, mac_key = ?
                WHERE id = ?
                """, index, pon, name, vlan.toString(), configuredGemPort, configuredServicePort,
                resetOpticalReading, resetOpticalReading, System.currentTimeMillis(), resetOpticalReading,
                gponSerial, gponSerial, hardwareMac, normalizeIdentifier(hardwareMac), id);
            if (changed == 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Autorização confirmada na OLT. O registro local foi removido durante a operação. Atualize a OLT.");
            }
            if (!epon && !digistarOlt && configuredServicePort == null) {
                progress.accept("Autorização confirmada. Não foi possível identificar a porta de serviço criada. Atualize a OLT.");
            }
        } catch (ResponseStatusException | java.io.UncheckedIOException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Operação interrompida. Confira a OLT.", ex);
        } catch (Exception ex) {
            LOG.warn("Falha na autorização da ONU {} na OLT {}", id, hostId, ex);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                ex instanceof java.io.IOException ? ex.getMessage() : "Autorização não confirmada. Confira a OLT.", ex);
        } finally {
            scanning.remove(hostId);
        }
    }

    public void changeProvisioning(long id, boolean rename, java.util.function.Consumer<String> progress) {
        var initial = findById(id);
        String hostId = initial.hostId();
        if (!scanning.add(hostId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A OLT está ocupada com outra operação. Tente novamente.");
        }
        try {
            var onu = findById(id);
            var credentials = hosts.credentials(hostId);
            String manufacturer = credentials == null ? "" : Objects.toString(credentials.manufacturer(), "");
            if (rename && "Digistar".equalsIgnoreCase(manufacturer)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "O ajuste de descrição não é suportado pela Digistar.");
            }
            if (onu.pon() == null || !onu.index().startsWith(onu.pon() + ":")) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "ONU sem posição válida. Atualize a OLT.");
            }
            String number = onu.index().substring(onu.pon().length() + 1);
            String description = rename ? onu.targetDescription(manufacturer) : null;
            if (rename && (description == null || !description.matches("[a-zA-Z0-9@._+-]{1,255}"))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "O login está ausente ou contém caracteres incompatíveis com a CLI.");
            }
            if (!"Datacom".equalsIgnoreCase(manufacturer) && !"V-Solution".equalsIgnoreCase(manufacturer)) {
                progress.accept(hostName(hosts.require(hostId)) + " · PON " + onu.ponPositionLabel()
                    + " · " + onu.loginOrMac(true) + ".");
            }
            if (rename && !"Datacom".equalsIgnoreCase(manufacturer) && !onu.descriptionDiffers(manufacturer)) {
                progress.accept("A descrição já corresponde ao login.");
                return;
            }
            switch (manufacturer.toLowerCase(Locale.ROOT)) {
                case "datacom" -> datacom.changeOnu(hostId, credentials, onu.pon(), number,
                    onu.serialNumber(), onu.mac(), description, progress);
                case "v-solution" -> vsolution.changeOnu(hostId, credentials, onu.pon(), number,
                    onu.serialNumber(), onu.mac(), description, progress);
                case "digistar" -> digistar.deleteOnu(hostId, credentials, onu.pon(), number, onu.serialNumber(), onu.mac(), progress);
                default -> throw new ResponseStatusException(HttpStatus.CONFLICT, "Fabricante da OLT não suportado.");
            }
            if (rename) saveDescription(id, description);
        } catch (DatacomOnuDiscovery.OnuNotFoundException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
        } catch (ResponseStatusException | java.io.UncheckedIOException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Operação interrompida. Confira a OLT.", ex);
        } catch (Exception ex) {
            LOG.warn("Falha na operação de provisionamento da ONU {} na OLT {}", id, hostId, ex);
            String detail = ex instanceof java.io.IOException ? ex.getMessage() : null;
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                detail == null ? "Resultado não confirmado. Confira a OLT antes de repetir a operação." : detail, ex);
        } finally {
            scanning.remove(hostId);
        }
    }

    public record DescriptionPreview(String id, String hostId, String olt, String position,
                                     String current, String description, String reason) {}

    private record DescriptionTarget(Onu onu, String number, DescriptionPreview preview) {}

    public List<DescriptionPreview> previewDescriptions(List<Long> ids) {
        return descriptionTargets(ids).stream().map(DescriptionTarget::preview).toList();
    }

    private List<DescriptionTarget> descriptionTargets(List<Long> ids) {
        var targets = ids.stream().distinct().map(this::descriptionTarget).sorted(
            Comparator.comparing((DescriptionTarget target) -> target.preview().olt(), String.CASE_INSENSITIVE_ORDER)
                .thenComparing(target -> target.preview().hostId())
                .thenComparing(target -> Objects.toString(target.onu() == null ? null : target.onu().pon(), ""),
                    (first, second) -> Arrays.compare(ponParts(first), ponParts(second)))
                .thenComparingInt(target -> target.number().isEmpty() ? -1 : Integer.parseInt(target.number())))
            .toList();
        return targets;
    }

    private static int[] ponParts(String pon) {
        return pon.matches("[0-9]{1,3}(?:/[0-9]{1,3}){1,2}")
            ? Arrays.stream(pon.split("/")).mapToInt(Integer::parseInt).toArray() : new int[0];
    }

    private DescriptionTarget descriptionTarget(long id) {
        Onu onu;
        try {
            onu = findById(id);
        } catch (ResponseStatusException ex) {
            return new DescriptionTarget(null, "", new DescriptionPreview(Long.toString(id), "", "—", "—",
                null, null, "ONU não encontrada no cadastro."));
        }
        var host = hosts.require(onu.hostId());
        var credentials = hosts.credentials(onu.hostId());
        String manufacturer = credentials == null ? "" : Objects.toString(credentials.manufacturer(), "");
        boolean datacomOlt = "Datacom".equalsIgnoreCase(manufacturer);
        boolean eponOlt = "V-Solution".equalsIgnoreCase(manufacturer);
        int ponSize = ponParts(Objects.toString(onu.pon(), "")).length;
        String prefix = onu.pon() + ":";
        String number = onu.index() != null && onu.index().startsWith(prefix)
            ? onu.index().substring(prefix.length()) : "";
        boolean validNumber = number.matches(datacomOlt ? "[0-9]{1,4}" : "[0-9]{1,5}");
        String description = onu.targetDescription(manufacturer);
        String reason = null;
        if ("Digistar".equalsIgnoreCase(manufacturer)) reason = "O ajuste de descrição não é suportado pela Digistar.";
        else if (description == null) reason = "Sem login vinculado.";
        else if (description.equals(onu.description())) reason = "Descrição já corresponde ao login.";
        else if (!datacomOlt && !eponOlt) reason = "Fabricante sem suporte ao ajuste.";
        else if (!onu.present() || ponSize != (datacomOlt ? 3 : 2) || !validNumber
                || (normalizeIdentifier(onu.mac()) == null && normalizeIdentifier(onu.serialNumber()) == null)) {
            reason = "Posição ou identificação da ONU indisponível.";
        } else if (!description.matches("[a-zA-Z0-9@._+-]{1," + (datacomOlt ? 64 : VSOLUTION_DESCRIPTION_LIMIT) + "}")) {
            reason = "Login incompatível com os caracteres ou o tamanho aceitos pela OLT.";
        }
        return new DescriptionTarget(onu, validNumber ? number : "", new DescriptionPreview(Long.toString(id),
            onu.hostId(), hostName(host), onu.ponPositionLabel(), onu.description(), description, reason));
    }

    public record DescriptionEvent(String state, String message, String timestamp, Integer processed) {
        static DescriptionEvent of(String state, String message, Integer processed) {
            return new DescriptionEvent(state, message, Instant.now().toString(), processed);
        }
    }

    public void adjustDescriptions(List<DescriptionPreview> confirmed, Consumer<DescriptionEvent> send) {
        var groups = confirmed.stream().collect(java.util.stream.Collectors.groupingBy(
            DescriptionPreview::hostId, LinkedHashMap::new, java.util.stream.Collectors.toList()));
        var report = new DescriptionReport(send);
        for (var group : groups.entrySet()) {
            String hostId = group.getKey();
            var rows = group.getValue();
            report.log("olt", rows.getFirst().olt());
            if (!scanning.add(hostId)) {
                rows.forEach(row -> report.result(row, "A OLT está ocupada com outra operação."));
                continue;
            }
            try {
                adjustDescriptionsOnOlt(hostId, rows, report);
            } finally {
                scanning.remove(hostId);
            }
        }
        report.log("finished", report.successes + " sucesso(s) · " + (report.processed - report.successes) + " falha(s).");
    }

    private void adjustDescriptionsOnOlt(String hostId, List<DescriptionPreview> rows, DescriptionReport report) {
        var credentials = hosts.credentials(hostId);
        if (credentials != null && "Datacom".equalsIgnoreCase(credentials.manufacturer())) {
            adjustDatacomDescriptions(hostId, credentials, rows, report);
            return;
        }
        var pending = new ArrayDeque<>(rows);
        while (!pending.isEmpty()) {
            int before = pending.size();
            OnuChangeSession.Work work = session -> {
                while (!pending.isEmpty()) {
                    var row = pending.getFirst();
                    var target = descriptionTarget(Long.parseLong(row.id()));
                    if (!row.equals(target.preview()) || target.preview().reason() != null) {
                        pending.removeFirst();
                        report.result(row, "O cadastro mudou desde a confirmação.");
                        continue;
                    }
                    report.log("onu", row.position() + " · " + row.description());
                    var onu = target.onu();
                    try {
                        session.change(onu.pon(), target.number(), onu.serialNumber(), onu.mac(), row.description());
                    } catch (java.io.UncheckedIOException ex) {
                        throw ex;
                    } catch (OnuChangeSession.SafeFailure ex) {
                        pending.removeFirst();
                        report.result(row, ex.getMessage());
                        continue;
                    } catch (Exception ex) {
                        pending.removeFirst();
                        report.result(row, descriptionError(ex));
                        throw ex;
                    }
                    pending.removeFirst();
                    report.result(row, saveConfirmedDescription(onu.id(), row.description()));
                }
            };
            try {
                if (credentials == null) throw new IllegalStateException("Credenciais indisponíveis.");
                vsolution.withOnuChangeSession(hostId, credentials, message -> report.log("running", message), work);
                report.log("running", "Conexão Telnet encerrada.");
            } catch (java.io.UncheckedIOException ex) {
                throw ex;
            } catch (Exception ex) {
                LOG.warn("Falha na sessão de ajuste de descrição da OLT {}", hostId, ex);
                if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
                if (ex instanceof VsolutionOnuDiscovery.UnconfirmedDescriptionException) {
                    pending.forEach(row -> report.result(row, "Processamento suspenso. Confira a configuração ativa da OLT."));
                    return;
                }
                if (pending.size() == before || Thread.currentThread().isInterrupted()) {
                    pending.forEach(row -> report.result(row, "Não foi possível utilizar a sessão da OLT. " + descriptionError(ex)));
                    return;
                }
                report.log("running", "Sessão encerrada após falha.");
            }
        }
    }

    private void adjustDatacomDescriptions(String hostId, HostRepository.Credentials credentials,
                                           List<DescriptionPreview> rows, DescriptionReport report) {
        var changes = new ArrayList<DatacomOnuDiscovery.DescriptionChange>();
        var pending = new LinkedHashMap<Long, DescriptionPreview>();
        for (var row : rows) {
            long id = Long.parseLong(row.id());
            var target = descriptionTarget(id);
            if (!row.equals(target.preview()) || target.preview().reason() != null) {
                report.result(row, "O cadastro mudou desde a confirmação.");
                continue;
            }
            var onu = target.onu();
            changes.add(new DatacomOnuDiscovery.DescriptionChange(id, onu.pon(), target.number(),
                onu.serialNumber(), onu.mac(), row.description()));
            pending.put(id, row);
        }
        if (changes.isEmpty()) return;

        try {
            datacom.changeDescriptions(hostId, credentials, changes, message -> report.log("running", message),
                (id, error) -> {
                    var row = pending.remove(id);
                    report.result(row, error == null ? saveConfirmedDescription(id, row.description()) : error);
                });
            report.log("running", "Conexão SSH encerrada.");
        } catch (java.io.UncheckedIOException ex) {
            throw ex;
        } catch (Exception ex) {
            LOG.warn("Falha na sessão de ajuste de descrição da OLT {}", hostId, ex);
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            pending.values().forEach(row -> report.result(row, descriptionError(ex)));
        }
    }

    private String saveConfirmedDescription(long id, String description) {
        try {
            saveDescription(id, description);
            return null;
        } catch (ResponseStatusException | DataAccessException ex) {
            LOG.warn("Falha ao salvar a descrição confirmada da ONU {}", id, ex);
            return "Descrição conferida na OLT, mas houve falha ao atualizar o cadastro local.";
        }
    }

    private static String descriptionError(Exception ex) {
        if (ex instanceof ResponseStatusException status) return status.getReason();
        if (ex instanceof java.io.IOException && ex.getMessage() != null) return ex.getMessage();
        return "Resultado não confirmado. Confira a OLT.";
    }

    private static final class DescriptionReport {
        private final Consumer<DescriptionEvent> send;
        private int processed;
        private int successes;

        private DescriptionReport(Consumer<DescriptionEvent> send) {
            this.send = send;
        }

        private void log(String state, String message) {
            send.accept(DescriptionEvent.of(state, message, null));
        }

        private void result(DescriptionPreview row, String error) {
            if (error == null) successes++;
            send.accept(DescriptionEvent.of(error == null ? "success" : "error",
                error == null ? null : row.olt() + " · " + row.position() + " · " + error, ++processed));
        }
    }

    private void saveDescription(long id, String description) {
        if (jdbc.update("UPDATE fiber_onu SET description = ? WHERE id = ?", description, id) == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Alteração confirmada na OLT. O registro local foi removido durante a operação. Atualize a OLT.");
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
            rs.getString(10), rs.getString(11), rs.getObject(12, Long.class), rs.getLong(13),
            rs.getString(14), rs.getString(15));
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

    public String readOpticalPower(long id) {
        var onu = findById(id);
        var credentials = hosts.credentials(onu.hostId());
        String manufacturer = credentials == null ? "" : Objects.toString(credentials.manufacturer(), "");
        boolean epon = "V-Solution".equalsIgnoreCase(manufacturer);
        boolean digistarOlt = "Digistar".equalsIgnoreCase(manufacturer);
        if (!epon && !digistarOlt && !"Datacom".equalsIgnoreCase(manufacturer)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Consulta de potência disponível para OLTs Datacom, Digistar e V-Solution.");
        }
        if (onu.pon() == null || !onu.index().startsWith(onu.pon() + ":")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "ONU sem posição válida na PON. Atualize a OLT.");
        }
        String number = onu.index().substring(onu.pon().length() + 1);
        if (digistarOlt) {
            return digistar.readOpticalPower(onu.hostId(), credentials, onu.pon(), number, onu.serialNumber(), onu.mac());
        }
        if (epon) {
            return vsolution.readOpticalPower(onu.hostId(), credentials, onu.pon(), number, onu.serialNumber(), onu.mac());
        }
        return datacom.readOnuSummary(onu.hostId(), credentials, onu.pon(), number, onu.serialNumber(), onu.mac());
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
        return scan(id, null, () -> {}, () -> {});
    }

    record ScanStep(String message, boolean warning) {
        ScanStep(String message) { this(message, false); }
    }

    ScanResult scan(String id, java.util.function.Consumer<ScanStep> progress, Runnable check, Runnable beginCommit) {
        check.run();
        olt(id);
        if (!scanning.add(id)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Já existe um escaneamento em andamento nesta OLT.");
        }
        try {
            var credentials = hosts.credentials(id);
            String manufacturer = credentials == null ? "" : Objects.toString(credentials.manufacturer(), "");
            var stages = new HashSet<String>();
            java.util.function.Consumer<String> commandProgress = command -> {
                check.run();
                String stage = scanStage(command);
                if (stage != null && stages.add(stage)) progress.accept(new ScanStep(stage));
            };
            var reading = switch (manufacturer.toLowerCase(Locale.ROOT)) {
                case "datacom" -> progress == null ? datacom.discover(id) : datacom.discover(id, commandProgress);
                case "digistar" -> progress == null ? digistar.discover(id, credentials) : digistar.discover(id, credentials, commandProgress);
                case "v-solution" -> progress == null ? vsolution.discover(id, credentials) : vsolution.discover(id, credentials, commandProgress);
                default -> throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Configure Datacom, Digistar ou V-Solution e valide o acesso nas configurações do host.");
            };
            check.run();
            long readAt = System.currentTimeMillis();
            if (progress != null) {
                progress.accept(new ScanStep("Coleta concluída: %d PONs e %d ONUs em memória."
                    .formatted(reading.ponCount(), reading.onus().size())));
                if (erpConfigured() && !reading.onus().isEmpty()) {
                    progress.accept(new ScanStep("Consultando vínculos de login no IXC."));
                }
            }
            var identifiers = validateReading(reading);
            var logins = fiberLogins(id, reading.onus());
            check.run();
            if (progress != null && erpConfigured() && !reading.onus().isEmpty() && logins == null) {
                progress.accept(new ScanStep("Consulta ao IXC falhou. Vínculos existentes serão preservados.", true));
            }
            var loginsByIdentifier = logins == null ? Map.<String, String>of() : logins.byIdentifier();
            var readings = reading.onus().stream()
                .map(onu -> new Onu(id, onu.index(), onu.mac(), onu.rx(), onu.description(), onu.pon(), onu.vlan(), true, onu.operationalState(), onu.serialNumber(), erpLogin(loginsByIdentifier, onu), readAt, null,
                    onu.gemPort(), onu.servicePort()))
                .toList();
            try {
                if (progress != null) progress.accept(new ScanStep("Gravando dados da OLT, posições das ONUs e histórico."));
                return transaction.execute(status -> {
                    var result = save(id, readings, reading, identifiers, logins, readAt, check);
                    beginCommit.run();
                    return result;
                });
            } catch (DataAccessException | TransactionException ex) {
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "A consulta da OLT terminou, mas ocorreu um erro ao salvar as ONUs no banco de dados.", ex);
            }
        } finally {
            scanning.remove(id);
        }
    }

    private static String scanStage(String command) {
        String query = command.startsWith("# ") ? command.substring(2) : command;
        if (query.startsWith("show running-config interface gpon ")) return "Avaliando configurações das interfaces GPON.";
        if (query.startsWith("show interface gpon ") && query.contains(" onu ")
                || query.startsWith("onu status ") || query.startsWith("show onu ") && query.contains(" ctc opm_diag")) {
            return "Consultando informações individuais das ONUs.";
        }
        if (query.startsWith("onu show") || query.startsWith("show onu auth-info")) return "Consultando ONUs por porta PON.";
        if (query.startsWith("show running-config service-port") || query.equals("bridge show")) return "Consultando VLANs das ONUs.";
        if (query.startsWith("show interface transceivers") || query.equals("olt show all")) return "Consultando módulos ópticos.";
        if (query.startsWith("show platform") || query.startsWith("show version")) return "Identificando o modelo da OLT.";
        if (query.equals("show running-config")) return "Lendo configurações da OLT.";
        if (query.startsWith("show interface") || query.equals("port status")) return "Identificando portas PON.";
        return null;
    }

    private IxcClient.FiberLogins fiberLogins(String id, List<ScannedOnu> onus) {
        if (!erpConfigured() || onus.isEmpty()) return null;
        var identifiers = new HashSet<String>();
        for (var onu : onus) {
            String mac = IxcClient.normalizeFiberIdentifier(onu.mac());
            String serial = IxcClient.normalizeFiberIdentifier(onu.serialNumber());
            if (mac != null) identifiers.add(mac);
            if (serial != null) identifiers.add(serial);
        }
        try {
            return ixc.findFiberLogins(identifiers);
        } catch (ResponseStatusException ex) {
            LOG.warn("Falha ao consultar os logins de fibra no IXC para a OLT {}: {}", id, ex.getReason());
            return null;
        }
    }

    private static String erpLogin(Map<String, String> logins, ScannedOnu onu) {
        String mac = IxcClient.normalizeFiberIdentifier(onu.mac());
        String serial = IxcClient.normalizeFiberIdentifier(onu.serialNumber());
        String macLogin = mac == null ? null : logins.get(mac);
        String serialLogin = serial == null ? null : logins.get(serial);
        String login = macLogin != null && !macLogin.isBlank() ? macLogin : serialLogin;
        return login == null || login.isBlank() ? null : login;
    }

    private static Map<String, String> validateReading(OltReading reading) {
        var ports = new HashSet<>(reading.ports());
        if (ports.isEmpty() || ports.size() != reading.ponCount() || ports.size() != reading.ports().size()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "A coleta não confirmou todas as portas PON.");
        }
        var positions = new HashSet<String>();
        var identifiers = new HashMap<String, String>();
        for (var onu : reading.onus()) {
            if (!ports.contains(onu.pon()) || !positions.add(onu.index())) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "Posição de ONU inválida ou duplicada na coleta: " + onu.index() + ".");
            }
            if (!"UP".equals(onu.operationalState()) && !"DOWN".equals(onu.operationalState())) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "A coleta não confirmou o estado da ONU na posição " + onu.index() + ".");
            }
            String mac = normalizeIdentifier(onu.mac());
            String serial = normalizeIdentifier(onu.serialNumber());
            if (mac == null && serial == null) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "ONU sem MAC ou serial na posição " + onu.index() + ".");
            }
            registerIdentifier(identifiers, mac, onu.index());
            registerIdentifier(identifiers, serial, onu.index());
        }
        return identifiers;
    }

    private static void registerIdentifier(Map<String, String> identifiers, String identifier, String position) {
        if (identifier != null) {
            identifiers.merge(identifier, position, (first, second) -> first.equals(second) ? first : "");
        }
    }

    private static Onu matchIdentity(List<Onu> candidates, String position, boolean uniqueInReading) {
        if (candidates.size() == 1 && uniqueInReading) return candidates.getFirst();
        return candidates.stream().filter(candidate -> position.equals(candidate.index())).findFirst().orElse(null);
    }

    private ScanResult save(String id, List<Onu> readings, OltReading reading, Map<String, String> identifiers,
                            IxcClient.FiberLogins logins, long readAt, Runnable check) {
        var previousPorts = jdbc.query("SELECT pon_ports FROM fiber_olt WHERE host_id = ? FOR UPDATE",
            (rs, row) -> rs.getString(1), id);
        if (previousPorts.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "OLT não encontrada.");
        }
        String ports = previousPorts.getFirst();
        if (ports != null && !ports.isBlank()
                && !new HashSet<>(reading.ports()).containsAll(Arrays.asList(ports.split(",")))) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                "A coleta não confirmou todas as portas PON conhecidas da OLT.");
        }
        jdbc.update("""
            UPDATE fiber_olt SET last_scan_at = ?, model = COALESCE(?, model), pon_count = ?, active_pon_count = ?, pon_ports = ?
            WHERE host_id = ?
            """, readAt, reading.model(), reading.ponCount(), reading.activePons(), String.join(",", reading.ports()), id);
        check.run();
        var previous = jdbc.query("SELECT " + ONU_COLUMNS + """
            FROM fiber_onu WHERE host_id = ?
            ORDER BY present DESC, last_read_at DESC NULLS LAST, id DESC
            FOR UPDATE
            """, FiberInventory::mapOnu, id);
        var serials = new HashMap<String, List<Onu>>();
        var macs = new HashMap<String, List<Onu>>();
        for (var onu : previous) {
            serials.computeIfAbsent(normalizeIdentifier(onu.serialNumber()), key -> new ArrayList<>()).add(onu);
            macs.computeIfAbsent(normalizeIdentifier(onu.mac()), key -> new ArrayList<>()).add(onu);
        }
        var candidatesByOwner = new HashMap<Onu, List<Onu>>();
        for (var onu : readings) {
            check.run();
            String serial = normalizeIdentifier(onu.serialNumber());
            String mac = normalizeIdentifier(onu.mac());
            Onu existing = serial == null ? null : matchIdentity(serials.getOrDefault(serial, List.of()),
                onu.index(), onu.index().equals(identifiers.get(serial)));
            if (existing == null && mac != null) {
                var candidates = macs.getOrDefault(mac, List.of());
                var compatible = candidates.stream()
                    .filter(candidate -> serial == null || normalizeIdentifier(candidate.serialNumber()) == null)
                    .toList();
                existing = matchIdentity(compatible, onu.index(),
                    candidates.size() == 1 && onu.index().equals(identifiers.get(mac)));
            }
            if (existing != null) {
                candidatesByOwner.computeIfAbsent(existing, key -> new ArrayList<>()).add(onu);
            }
        }

        var matches = new HashMap<String, Onu>();
        var retained = new HashSet<Long>();
        for (var entry : candidatesByOwner.entrySet()) {
            var existing = entry.getKey();
            var readingOnu = matchIdentity(entry.getValue(), existing.index(), true);
            if (readingOnu != null && !loginReassigned(existing, readingOnu, logins)) {
                retained.add(existing.id());
                matches.put(readingOnu.index(), existing);
            }
        }
        for (var onu : previous) {
            check.run();
            if (!retained.contains(onu.id())) deleteOnu(onu.id());
        }

        int added = 0;
        int updated = 0;
        for (var onu : readings) {
            check.run();
            String macKey = normalizeIdentifier(onu.mac());
            String serialKey = normalizeIdentifier(onu.serialNumber());
            Onu existing = matches.get(onu.index());
            if (existing == null) {
                jdbc.update("""
                    INSERT INTO fiber_onu(host_id, onu_index, mac, mac_key, rx_dbm, description, pon, vlan,
                        present, operational_state, serial_number, serial_key, erp_login, last_read_at, gem_port, service_port)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, TRUE, ?, ?, ?, ?, ?, ?, ?)
                    """, id, onu.index(), onu.mac(), macKey, onu.signal(), onu.description(), onu.pon(), onu.vlan(),
                    onu.operationalState(), onu.serialNumber(), serialKey, onu.erpLogin(), readAt, onu.gemPort(), onu.servicePort());
                added++;
            } else {
                String mac = macKey == null ? retainIdentifier(identifiers, onu.index(), existing.mac()) : onu.mac();
                String serial = serialKey == null
                    ? retainIdentifier(identifiers, onu.index(), existing.serialNumber()) : onu.serialNumber();
                boolean refreshLogin = logins != null && (existing.erpLogin() == null
                    || !logins.activeLogins().contains(existing.erpLogin()));
                jdbc.update("""
                    UPDATE fiber_onu SET onu_index = ?, mac = ?, mac_key = ?, rx_dbm = ?,
                        description = ?, pon = ?, vlan = ?, present = TRUE, operational_state = ?,
                        serial_number = ?, serial_key = ?,
                        erp_login = CASE WHEN ? THEN CAST(? AS VARCHAR) ELSE erp_login END,
                        erp_login_manual = CASE WHEN ? THEN FALSE ELSE erp_login_manual END,
                        last_read_at = ?, gem_port = ?, service_port = ?
                    WHERE id = ?
                    """, onu.index(), mac, normalizeIdentifier(mac), onu.signal(), onu.description(), onu.pon(),
                    onu.vlan(), onu.operationalState(), serial, normalizeIdentifier(serial),
                    refreshLogin, onu.erpLogin(), refreshLogin, readAt,
                    onu.gemPort(), onu.servicePort(), existing.id());
                updated++;
            }
        }
        check.run();
        jdbc.update("""
            INSERT INTO fiber_onu_history(onu_id, host_id, onu_index, collected_at, mac, serial_number, description,
                pon, vlan, rx_dbm, operational_state)
            SELECT id, host_id, onu_index, last_read_at, mac_key, serial_key,
                description, pon, vlan, rx_dbm, operational_state
            FROM fiber_onu WHERE host_id = ? AND present = TRUE AND last_read_at = ?
            """, id, readAt);
        return new ScanResult(readings.size(), added, updated);
    }

    private static String retainIdentifier(Map<String, String> identifiers, String position, String value) {
        String key = normalizeIdentifier(value);
        if (key == null) return null;
        String owner = identifiers.putIfAbsent(key, position);
        return owner == null || owner.equals(position) ? value : null;
    }

    private static boolean loginReassigned(Onu existing, Onu reading, IxcClient.FiberLogins logins) {
        return existing.erpLogin() != null && !existing.erpLogin().isBlank()
            && logins != null && !logins.activeLogins().contains(existing.erpLogin())
            && reading.erpLogin() != null && !reading.erpLogin().isBlank()
            && !existing.erpLogin().equals(reading.erpLogin());
    }
}
