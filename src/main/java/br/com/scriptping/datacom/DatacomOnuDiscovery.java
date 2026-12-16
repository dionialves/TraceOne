package br.com.scriptping.datacom;

import br.com.scriptping.fiber.OltReading;
import br.com.scriptping.fiber.OnuChangeSession;
import br.com.scriptping.fiber.ScannedOnu;
import br.com.scriptping.equipment.EquipmentProvider.Connection;
import br.com.scriptping.hosts.HostConnections;
import br.com.scriptping.hosts.HostRepository;
import br.com.scriptping.ubiquiti.UbiquitiSsh;
import java.io.IOException;
import java.math.BigDecimal;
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
        "^service-port ([0-9]+) gpon (" + PON + ") onu ([0-9]{1,4})(?: |$)");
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

    public OltReading discover(String hostId) {
        return discover(hostId, null);
    }

    public OltReading discover(String hostId, java.util.function.Consumer<String> progress) {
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
            cli.logProvisioning(progress);
            return collect(cli);
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (DatacomCli.CommandTimeoutException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                ex.getMessage() + " Os dados anteriores foram preservados.", ex);
        } catch (java.io.UncheckedIOException | java.util.concurrent.CancellationException ex) {
            throw ex;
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

    public String readOnuSummary(String hostId, HostRepository.Credentials credentials,
                                             String pon, String number, String serial, String mac) {
        if (!pon.matches(PON) || !number.matches("[0-9]{1,4}")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Posição GPON inválida. Atualize a OLT.");
        }
        if (!slots.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Há outras consultas Datacom em andamento. Tente novamente.");
        }
        try {
            var host = hosts.target(hostId);
            var connection = settings.requireSsh(host, credentials);
            try (var link = ssh.connect(host.ip(), connection); var cli = link.datacomCli()) {
                String output = cli.readOnu(pon, number).orElseThrow(() ->
                    new ResponseStatusException(HttpStatus.NOT_FOUND, "ONU não encontrada na OLT."));
                var reportedSerial = SERIAL.matcher(output);
                String actualSerial = reportedSerial.find() ? reportedSerial.group(1) : null;
                String actualMac = mac(output);
                if ((serial != null && actualSerial != null) || (mac != null && actualMac != null)) {
                    try {
                        new ScannedOnu(pon, number, null, actualMac, null, null, null, actualSerial)
                            .verifyIdentity(serial, mac);
                    } catch (IOException ex) {
                        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "ONU não encontrada na posição cadastrada.", ex);
                    }
                }
                String configuration;
                try {
                    configuration = cli.command(servicePortQuery(pon, number));
                    if (configuration.isBlank()) configuration = "Nenhum service-port configurado para a ONU.";
                } catch (IOException ex) {
                    configuration = "Falha ao consultar a configuração de service-port na OLT.";
                }
                return protectOnuOutput(output) + "\n\nConfiguração de service-port\n" + protectOnuOutput(configuration);
            }
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Consulta de potência interrompida.", ex);
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                "Não foi possível consultar a potência via SSH. Confira o acesso à OLT.", ex);
        } finally {
            slots.release();
        }
    }

    static String protectOnuOutput(String output) {
        return output.replaceAll(
            "(?im)^(\\h*[^:\\r\\n]*\\b(?:password|secret|community|authentication-key)\\b[^:\\r\\n]*:\\h*)\\S[^\\r\\n]*$",
            "$1[valor protegido]");
    }

    public static final class OnuNotFoundException extends IOException {
        private OnuNotFoundException() {
            super("ONU não encontrada na OLT. Ela já está desautorizada.");
        }
    }

    public void changeOnu(String hostId, HostRepository.Credentials credentials, String pon, String number,
                          String serial, String mac, String description, java.util.function.Consumer<String> progress)
            throws Exception {
        if (!pon.matches(PON) || !number.matches("[0-9]{1,4}")) throw new IOException("Posição GPON inválida.");
        var host = hosts.target(hostId);
        var connection = settings.requireSsh(host, credentials);
        progress.accept("Conectando via SSH a " + host.ip() + ".");
        try (var link = ssh.connect(host.ip(), connection); var cli = link.datacomCli()) {
            cli.logProvisioning(progress);
            changeOnu(cli, pon, number, serial, mac, description);
        }
    }

    public record DescriptionChange(long id, String pon, String number, String serial, String mac, String description) {}

    public void changeDescriptions(String hostId, HostRepository.Credentials credentials, List<DescriptionChange> changes,
                                   java.util.function.Consumer<String> progress,
                                   java.util.function.BiConsumer<Long, String> result) throws Exception {
        var host = hosts.target(hostId);
        var connection = settings.requireSsh(host, credentials);
        progress.accept("Conectando via SSH a " + host.ip() + ".");
        try (var link = ssh.connect(host.ip(), connection); var cli = link.datacomCli()) {
            cli.logProvisioning(progress);
            changeDescriptions(cli, changes, result);
        }
    }

    static void changeDescriptions(DatacomCli cli, List<DescriptionChange> changes,
                                   java.util.function.BiConsumer<Long, String> result) throws Exception {
        var byPon = new LinkedHashMap<String, List<DescriptionChange>>();
        for (var change : changes) {
            if (!change.pon().matches(PON) || !change.number().matches("[0-9]{1,4}")
                    || !change.description().matches("[a-zA-Z0-9@._+-]{1,64}")) {
                result.accept(change.id(), "Parâmetros inválidos para a configuração GPON.");
                continue;
            }
            try {
                verifyOnu(cli.readOnu(change.pon(), change.number()), change.pon(), change.number(), change.serial(), change.mac());
                byPon.computeIfAbsent(change.pon(), ignored -> new ArrayList<>()).add(change);
            } catch (OnuNotFoundException ex) {
                result.accept(change.id(), "ONU não encontrada na OLT.");
            } catch (OnuChangeSession.SafeFailure ex) {
                result.accept(change.id(), ex.getMessage());
            }
        }
        if (byPon.isEmpty()) return;

        cli.beginOnuChange();
        var lastGroup = byPon.lastEntry();
        for (var entry : byPon.entrySet()) {
            cli.enterGpon(entry.getKey());
            var group = entry.getValue();
            for (int index = 0; index < group.size(); index++) {
                var change = group.get(index);
                if (index > 0) cli.exitOnu(entry.getKey());
                cli.stageOnuDescription(change.number(), change.description());
            }
            if (!entry.getKey().equals(lastGroup.getKey())) cli.topConfiguration();
        }
        String lastOnu = lastGroup.getValue().getLast().number();
        cli.commitOnuChanges(lastOnu);

        for (var group : byPon.values()) {
            for (var change : group) {
                String error = null;
                try {
                    String detail = verifyOnu(cli.readOnu(change.pon(), change.number(), lastOnu),
                        change.pon(), change.number(), change.serial(), change.mac());
                    var name = Pattern.compile("(?im)^\\h*Name\\h*:\\h*(.*?)\\h*$").matcher(detail);
                    if (!name.find() || !change.description().equals(name.group(1))) {
                        error = "A OLT não confirmou a nova descrição da ONU.";
                    }
                } catch (OnuNotFoundException | OnuChangeSession.SafeFailure ex) {
                    error = "A OLT não confirmou a identidade da ONU após o commit.";
                }
                result.accept(change.id(), error);
            }
        }
    }

    private static void changeOnu(DatacomCli cli, String pon, String number, String serial, String mac,
                                  String description) throws Exception {
        verifyOnu(cli.readOnu(pon, number), pon, number, serial, mac);
        List<String> services = List.of();
        if (description == null) {
            services = servicePorts(pon, number, cli.command(servicePortQuery(pon, number)));
        }
        cli.beginOnuChange();
        cli.changeOnu(pon, number, description, services);
    }

    private static String servicePortQuery(String pon, String number) {
        return "show running-config service-port gpon " + pon + " | context-match onu." + number + "[^0-9]";
    }

    private static String verifyOnu(Optional<String> reading, String pon, String number, String serial, String mac)
            throws IOException {
        String detail = reading.orElseThrow(OnuNotFoundException::new);
        var reportedSerial = SERIAL.matcher(detail);
        new ScannedOnu(pon, number, null, mac(detail), null, null, null,
            reportedSerial.find() ? reportedSerial.group(1) : null).verifyIdentity(serial, mac);
        return detail;
    }

    public record Authorization(int number, String servicePort) {}

    public Authorization authorizeOnu(String hostId, HostRepository.Credentials credentials, String pon, Integer number,
                            String name, String serial, int vlan, Integer servicePort,
                            java.util.function.Consumer<String> progress) throws Exception {
        var host = hosts.target(hostId);
        var connection = settings.requireSsh(host, credentials);
        progress.accept("Conectando via SSH a " + host.ip() + ".");
        try (var link = ssh.connect(host.ip(), connection); var cli = link.datacomCli()) {
            cli.logProvisioning(progress);
            cli.beginOnuChange();
            var configured = configuredOnus(pon, cli.readDuringOnuChange("show running-config interface gpon " + pon));
            if (configured.stream().anyMatch(onu -> serial.equalsIgnoreCase(onu.serialNumber()))) {
                throw new IOException("O serial GPON já está autorizado nesta PON.");
            }
            if (number != null && configured.stream().anyMatch(onu -> number.toString().equals(onu.number()))) {
                throw new IOException("O número da ONU já está ocupado nesta PON.");
            }
            int selected = number == null ? freeOnuNumber(configured) : number;
            cli.authorizeOnu(pon, selected, name, serial, vlan, servicePort);
            if (servicePort != null) return new Authorization(selected, servicePort.toString());

            cli.logProvisioning(null);
            try {
                cli.topConfiguration();
                String onuNumber = Integer.toString(selected);
                var ports = servicePorts(pon, onuNumber, cli.readDuringOnuChange(servicePortQuery(pon, onuNumber)));
                if (!ports.isEmpty()) return new Authorization(selected, String.join(", ", ports));
            } catch (InterruptedException ex) {
                throw ex;
            } catch (Exception ex) {
                // The commit already succeeded. Keep the confirmed ONU position and VLAN.
            }
            return new Authorization(selected, null);
        }
    }

    static int freeOnuNumber(List<ScannedOnu> onus) throws IOException {
        var occupied = onus.stream().map(ScannedOnu::number).collect(Collectors.toSet());
        for (int number = 0; number <= 127; number++) {
            if (!occupied.contains(Integer.toString(number))) return number;
        }
        throw new IOException("Não há número livre na PON.");
    }

    static List<String> servicePorts(String pon, String number, String output) throws IOException {
        var result = new LinkedHashSet<String>();
        for (String block : output.split("(?m)(?=^service-port )")) {
            String config = block.strip();
            if (config.isEmpty() || config.equals("!")) continue;
            var service = SERVICE.matcher(config.replaceAll("\\s+", " "));
            if (!service.find()) throw new IOException("Configuração de service-port Datacom não reconhecida.");
            if (pon.equals(service.group(2)) && number.equals(service.group(3))) result.add(service.group(1));
        }
        return List.copyOf(result);
    }

    static OltReading collect(DatacomCli cli) throws Exception {
        var ports = gponPorts(cli);
        var configured = new ArrayList<ScannedOnu>();
        for (String pon : ports) {
            String config = required(cli, "show running-config interface gpon " + pon);
            if (!config.stripTrailing().endsWith("\n!")) {
                throw new IOException("Configuração incompleta da interface GPON " + pon + ".");
            }
            configured.addAll(configuredOnus(pon, config));
        }
        String serviceConfig = configured.isEmpty() ? "" : required(cli, "show running-config service-port");
        var vlans = vlans(serviceConfig);
        var servicePorts = inventoryServicePorts(serviceConfig);
        var activePorts = configured.stream().map(ScannedOnu::pon).collect(Collectors.toCollection(HashSet::new));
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

        var result = new ArrayList<ScannedOnu>();
        for (var onu : configured) {
            String mac = null;
            BigDecimal rx = null;
            String state = null;
            String serial = onu.serialNumber();
            if (detailAvailable) {
                String command = "show interface gpon " + onu.pon() + " onu " + onu.number();
                try {
                    String detail = optional(cli, command);
                    mac = mac(detail);
                    var reportedSerial = SERIAL.matcher(detail);
                    if (reportedSerial.find() && serial != null && !serial.equalsIgnoreCase(reportedSerial.group(1))) {
                        throw new IOException("O serial da ONU mudou durante a coleta.");
                    }
                    var operational = OPER_STATE.matcher(detail);
                    if (operational.find()) state = operational.group(1).toUpperCase(Locale.ROOT);
                    rx = rx(detail);
                    if (rx == null && !"DOWN".equals(state)) {
                        rx = rx(optional(cli, command + " optical-info"));
                    }
                } catch (IOException ex) {
                    // Configuration inventory is complete. Stop optional queries after a transport failure.
                    detailAvailable = false;
                }
            }
            result.add(new ScannedOnu(onu.pon(), onu.number(), onu.description(), mac, rx, vlans.get(onu.index()),
                state, serial, null, servicePorts.get(onu.index())));
        }
        String model = null;
        if (detailAvailable) {
            try {
                model = DatacomData.overview(optional(cli, "show platform"), "", "", "", "").get("board-name");
            } catch (IOException | IllegalArgumentException ex) {
                // The platform model is optional; keep the ONU and PON inventory.
            }
        }
        return new OltReading(List.copyOf(result), ports.size(), model, activePorts.size(), ports);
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

    static List<ScannedOnu> configuredOnus(String pon, String output) throws IOException {
        var header = INTERFACE.matcher(output);
        if (!header.find() || !pon.equals(header.group(1))) throw new IOException("Unrecognized GPON configuration");
        var onus = new ArrayList<ScannedOnu>();
        String number = null;
        String description = null;
        String serial = null;
        int indent = 0;
        for (String line : output.substring(header.end()).lines().toList()) {
            if (line.isBlank()) continue;
            int depth = line.length() - line.stripLeading().length();
            if (number != null && depth <= indent) {
                onus.add(new ScannedOnu(pon, number, description, null, null, null, null, serial));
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
        if (number != null) onus.add(new ScannedOnu(pon, number, description, null, null, null, null, serial));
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
                    byOnu.computeIfAbsent(service.group(2) + ":" + service.group(3), key -> new TreeSet<>()).add(id);
                }
            }
        }
        return byOnu.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey,
            entry -> entry.getValue().stream().map(String::valueOf).collect(Collectors.joining(", "))));
    }

    static Map<String, String> inventoryServicePorts(String output) {
        var byOnu = new HashMap<String, SortedSet<String>>();
        for (String block : output.split("(?m)(?=^service-port )")) {
            var service = SERVICE.matcher(block.strip().replaceAll("\\s+", " "));
            if (!service.find()) continue;
            String index = service.group(2) + ":" + service.group(3);
            byOnu.computeIfAbsent(index,
                ignored -> new TreeSet<>(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder())))
                .add(service.group(1));
        }
        return byOnu.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey,
            entry -> String.join(", ", entry.getValue())));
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
