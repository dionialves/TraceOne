package br.com.scriptping.datacom;

import br.com.scriptping.equipment.EquipmentProvider.Connection;
import br.com.scriptping.hosts.HostConnections;
import br.com.scriptping.hosts.HostRepository;
import br.com.scriptping.ubiquiti.UbiquitiSsh;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class DatacomOnuDiscovery {
    private static final String PON = "[0-9]{1,3}(?:/[0-9]{1,3}){2}";
    private static final Pattern GPON_ROW = Pattern.compile(
        "(?im)^\\h*(?:gpon[-\\h]+)?([0-9]{1,3}\\h*/\\h*[0-9]{1,3}\\h*/\\h*[0-9]{1,3})(?=\\h|\\||$)");
    private static final Pattern ACTIVE_TRANSCEIVER = Pattern.compile(
        "(?im)^\\h*gpon[-\\h]+(" + PON + ")\\h*\\|\\h*No\\h*\\|[^\\r\\n]*$");
    private static final Pattern INTERFACE = Pattern.compile("(?m)^interface gpon (" + PON + ")[ \t]*$");
    private static final Pattern ONU = Pattern.compile("^([ \t]+)onu ([0-9]{1,4})[ \t]*$");
    private static final Pattern SERVICE = Pattern.compile(
        "^service-port [0-9]+ gpon (" + PON + ") onu ([0-9]{1,4})(?: |$)");
    private static final Pattern SERVICE_VLAN = Pattern.compile(
        "\\baction vlan (?:replace|add) vlan-id ([0-9]{1,4})(?: |$)");
    private static final Pattern MAC = Pattern.compile(
        "(?im)^\\h*(?:onu[- ]mac(?:[- ]address)?|mac[- ]address)\\h*(?:[:=]\\h*)?"
            + "([0-9a-f]{2}(?:[:-][0-9a-f]{2}){5}|[0-9a-f]{12})[;\\h]*$");
    private static final Pattern RX = Pattern.compile(
        "(?im)^\\h*(?:onu[- ]+)?rx[- ]+(?:optical[- ]+)?power(?:\\h*(?:\\(dBm\\)|\\[dBm\\]))?"
            + "\\h*(?:[:=]\\h*)?(-?[0-9]{1,3}(?:[.,][0-9]{1,8})?)\\h*(?:dBm)?[;\\h]*$");
    private static final Pattern OPER_STATE = Pattern.compile("(?im)^\\h*Operational state\\h*:\\h*(Up|Down)\\h*$");
    private static final Pattern SERIAL = Pattern.compile(
        "(?im)^\\h*(?:serial-number\\h+|serial number\\h*:\\h*)([a-z0-9-]{1,64})\\h*$");
    private final Semaphore slots = new Semaphore(2);
    private final HostRepository hosts;
    private final HostConnections settings;
    private final UbiquitiSsh ssh;

    public DatacomOnuDiscovery(HostRepository hosts, HostConnections settings, UbiquitiSsh ssh) {
        this.hosts = hosts;
        this.settings = settings;
        this.ssh = ssh;
    }

    public record Onu(String pon, String number, String description, String mac, BigDecimal rx, String vlan, String operationalState, String serialNumber) {
        public String index() { return pon + ":" + number; }
    }

    public record Reading(List<Onu> onus, int ponCount, String model, int activePons, List<String> ports) {
        public Reading(List<Onu> onus, int ponCount, String model, int activePons) {
            this(onus, ponCount, model, activePons, onus.stream().map(Onu::pon).distinct().toList());
        }
    }

    public Reading discover(String hostId) {
        var host = hosts.target(hostId);
        var credentials = hosts.credentials(hostId);
        if (credentials == null || !"Datacom".equalsIgnoreCase(credentials.manufacturer())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Configure o fabricante Datacom e valide o acesso SSH nas configurações do host.");
        }
        Connection connection;
        try {
            connection = settings.requireSsh(host, credentials);
        } catch (IllegalStateException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "Não foi possível abrir a credencial SSH. Confira o arquivo de proteção ou salve e valide a senha novamente nas configurações do host.", ex);
        }
        if (!slots.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Há outras OLTs em escaneamento. Tente novamente.");
        }
        try (var link = ssh.connect(host.ip(), connection); var cli = link.datacomCli()) {
            return collect(cli);
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (DatacomCli.CommandTimeoutException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                ex.getMessage() + " Os dados anteriores foram preservados.", ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Escaneamento SSH interrompido.", ex);
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                "Falha no escaneamento SSH Datacom. Confira o acesso e a versão do DmOS. Os dados anteriores foram preservados.", ex);
        } finally {
            slots.release();
        }
    }

    static Reading collect(DatacomCli cli) throws Exception {
        var ports = gponPorts(cli);
        var configured = new ArrayList<Onu>();
        for (String pon : ports) {
            configured.addAll(configuredOnus(pon, required(cli, "show running-config interface gpon " + pon)));
        }
        var vlans = configured.isEmpty() ? Map.<String, String>of()
            : vlans(required(cli, "show running-config service-port"));
        var activePorts = configured.stream().map(Onu::pon).collect(Collectors.toCollection(HashSet::new));
        boolean detailAvailable = true;
        try {
            var status = ACTIVE_TRANSCEIVER.matcher(optional(cli, "show interface transceivers gpon status"));
            while (status.find()) {
                if (ports.contains(status.group(1))) activePorts.add(status.group(1));
            }
        } catch (IOException ex) {
            // The provisioned ONUs still identify active ports.
            detailAvailable = false;
        }

        var result = new ArrayList<Onu>();
        long deadline = System.nanoTime() + Duration.ofSeconds(75).toNanos();
        for (var onu : configured) {
            String mac = null;
            BigDecimal rx = null;
            String state = null;
            String serial = onu.serialNumber();
            if (detailAvailable && System.nanoTime() < deadline) {
                String command = "show interface gpon " + onu.pon() + " onu " + onu.number();
                try {
                    String detail = optional(cli, command);
                    mac = mac(detail);
                    var reportedSerial = SERIAL.matcher(detail);
                    if (reportedSerial.find()) serial = reportedSerial.group(1);
                    var operational = OPER_STATE.matcher(detail);
                    if (operational.find()) state = operational.group(1).toUpperCase(Locale.ROOT);
                    rx = rx(detail);
                    if (rx == null && !"DOWN".equals(state) && System.nanoTime() < deadline) {
                        rx = rx(optional(cli, command + " optical-info"));
                    }
                } catch (IOException ex) {
                    // Configuration inventory is complete. Stop optional queries after a transport failure.
                    detailAvailable = false;
                }
            }
            result.add(new Onu(onu.pon(), onu.number(), onu.description(), mac, rx, vlans.get(onu.index()), state, serial));
        }
        String model = null;
        if (detailAvailable) {
            try {
                model = DatacomData.overview(optional(cli, "show platform"), "", "", "", "").get("board-name");
            } catch (IOException | IllegalArgumentException ex) {
                // The platform model is optional; keep the ONU and PON inventory.
            }
        }
        return new Reading(List.copyOf(result), ports.size(), model, activePorts.size(), ports);
    }

    private static List<String> gponPorts(DatacomCli cli) throws Exception {
        var rows = GPON_ROW.matcher(optional(cli, "show interface gpon brief"));
        var ports = new LinkedHashSet<String>();
        while (rows.find()) {
            ports.add(rows.group(1).replaceAll("\\h+", ""));
        }
        if (!ports.isEmpty()) return List.copyOf(ports);

        var fallback = DatacomData.links(required(cli, "show interface link")).stream()
            .map(row -> row.get("name")).filter(name -> name.startsWith("gpon-"))
            .map(name -> name.substring("gpon-".length())).distinct().toList();
        if (fallback.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                "Nenhuma porta GPON foi identificada em show interface gpon brief ou show interface link.");
        }
        return fallback;
    }

    private static String required(DatacomCli cli, String command) throws Exception {
        try {
            return cli.command(command);
        } catch (DatacomCli.CommandRejectedException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                "O DmOS rejeitou o comando " + command + ". Os dados anteriores foram preservados.", ex);
        }
    }

    private static String optional(DatacomCli cli, String command) throws Exception {
        try {
            return cli.command(command);
        } catch (DatacomCli.CommandRejectedException ex) {
            return "";
        }
    }

    static List<Onu> configuredOnus(String pon, String output) throws IOException {
        var header = INTERFACE.matcher(output);
        if (!header.find() || !pon.equals(header.group(1))) throw new IOException("Unrecognized GPON configuration");
        var onus = new ArrayList<Onu>();
        String number = null;
        String description = null;
        String serial = null;
        int indent = 0;
        for (String line : output.substring(header.end()).lines().toList()) {
            if (line.isBlank()) continue;
            int depth = line.length() - line.stripLeading().length();
            if (number != null && depth <= indent) {
                onus.add(new Onu(pon, number, description, null, null, null, null, serial));
                number = null;
                description = null;
                serial = null;
            }
            if (depth == 0) break;
            var entry = ONU.matcher(line);
            if (entry.matches() && number == null) {
                number = entry.group(2);
                indent = depth;
            } else if (number != null && line.stripLeading().startsWith("serial-number ") && SERIAL.matcher(line).matches()) {
                serial = line.strip().substring("serial-number".length()).strip();
            } else if (number != null && description == null && line.stripLeading().startsWith("name ")) {
                description = line.strip().substring(5).replaceAll("^\"|\"$", "");
            }
        }
        if (number != null) onus.add(new Onu(pon, number, description, null, null, null, null, serial));
        return onus;
    }

    static Map<String, String> vlans(String output) {
        var byOnu = new HashMap<String, SortedSet<Integer>>();
        for (String block : output.split("(?m)(?=^service-port )")) {
            String flat = block.strip().replaceAll("\\s+", " ");
            var service = SERVICE.matcher(flat);
            if (!service.find()) continue;
            var vlan = SERVICE_VLAN.matcher(flat);
            while (vlan.find()) {
                int id = Integer.parseInt(vlan.group(1));
                if (id > 0 && id < 4095) {
                    byOnu.computeIfAbsent(service.group(1) + ":" + service.group(2), key -> new TreeSet<>()).add(id);
                }
            }
        }
        return byOnu.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey,
            entry -> entry.getValue().stream().map(String::valueOf).collect(Collectors.joining(", "))));
    }

    static String mac(String output) {
        var value = MAC.matcher(output);
        if (!value.find()) return null;
        String address = value.group(1).replaceAll("[:-]", "").toUpperCase(Locale.ROOT);
        return address.matches("0{12}|F{12}") ? null : address.replaceAll("(.{2})(?!$)", "$1:");
    }

    static BigDecimal rx(String output) {
        var value = RX.matcher(output);
        if (!value.find()) return null;
        return new BigDecimal(value.group(1).replace(',', '.'));
    }
}
