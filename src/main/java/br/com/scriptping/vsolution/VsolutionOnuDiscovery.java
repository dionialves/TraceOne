package br.com.scriptping.vsolution;

import br.com.scriptping.fiber.OltReading;
import br.com.scriptping.fiber.ScannedOnu;
import br.com.scriptping.hosts.HostConnections;
import br.com.scriptping.hosts.HostRepository;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class VsolutionOnuDiscovery {
    private static final Pattern PORT = Pattern.compile("interface epon (\\d{1,3}/\\d{1,3})");
    private static final String MAC = "(?:[0-9a-f]{2}:){5}[0-9a-f]{2}";
    private static final Pattern CONFIRMED = Pattern.compile("(?i)confirm onu mac (" + MAC + ") onuid (\\d{1,5})(?: .*)?");
    private static final Pattern DESCRIPTION = Pattern.compile("onu (\\d{1,5}) description (.+)");
    private static final Pattern BINDING = Pattern.compile("onu (\\d{1,5}) profile srv id (\\d+)");
    private static final Pattern PVID = Pattern.compile("onu (\\d{1,5}) ctc eth \\d+ vlan pvid (\\d+)(?: .*)?");
    private static final Pattern PROFILE = Pattern.compile("profile srv id (\\d+)");
    private static final Pattern DEFAULT_VLAN = Pattern.compile("modify ctc eth (?:all|\\d+) vlan default (\\d+)(?: .*)?");
    private static final Pattern EMPTY = Pattern.compile("(?i)^no (?:authenticated |authorized )?onus?(?: (?:found|registered))?[.!]?$");
    private static final Pattern HEADER = Pattern.compile("(?i)^ONU-ID\\h+LLID\\h+Status\\h+MAC\\h+Address\\b.*");
    private static final Pattern ROW = Pattern.compile("(?i)^EPON(\\d+/\\d+):(\\d{1,5})\\h+\\S+\\h+(\\S+)\\h+("
        + MAC + ")\\h+\\S+\\h+(?:(.*?)\\h{2,})?(\\S+)\\h+(?:Auth|Unauth)\\h+.*$");
    private static final Pattern RX = Pattern.compile("(?im)^\\h*RX Power\\h*:.*?\\((-?\\d+(?:\\.\\d+)?)\\h*dBm\\)");
    private static final Pattern MODEL = Pattern.compile("(?im)^\\h*Hardware Version\\h*:\\h*(.+)$");

    private final HostRepository hosts;
    private final HostConnections connections;
    private final VsolutionTelnet telnet;

    public VsolutionOnuDiscovery(HostRepository hosts, HostConnections connections, VsolutionTelnet telnet) {
        this.hosts = hosts;
        this.connections = connections;
        this.telnet = telnet;
    }

    public OltReading discover(String id, HostRepository.Credentials credentials) {
        var host = hosts.target(id);
        var connection = connections.require(host, credentials);
        try (var cli = telnet.open(host.ip(), connection, 30)) {
            String prompt = cli.enterConfiguration(connection);
            var config = parseConfiguration(VsolutionTelnet.configuration(cli.command("show running-config", prompt)));
            String model = model(cli.command("show version", prompt));
            String prefix = prompt.substring(0, prompt.length() - "(config)#".length());
            var inventory = new LinkedHashMap<String, ScannedOnu>();
            int active = 0;
            // Only update persistent inventory after every PON has returned a valid table.
            for (String port : config.ports()) {
                String ponPrompt = prefix + "(config-pon-" + port + ")#";
                cli.command("interface epon " + port, ponPrompt);
                var onus = merge(config, port, cli.command("show onu auth-info", ponPrompt));
                cli.command("exit", prompt);
                if (!onus.isEmpty()) active++;
                for (var onu : onus) inventory.put(onu.index(), onu);
            }
            collectRx(cli, prompt, prefix, config.ports(), inventory);
            return new OltReading(List.copyOf(inventory.values()), config.ports().size(), model, active, config.ports());
        } catch (IOException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                "Falha ao ler a OLT V-Solution via Telnet. O inventário anterior foi preservado.", ex);
        }
    }

    private static void collectRx(VsolutionTelnet.Session cli, String prompt, String prefix, List<String> ports,
                                  Map<String, ScannedOnu> inventory) {
        var onlineByPort = new LinkedHashMap<String, List<ScannedOnu>>();
        for (var onu : inventory.values()) {
            if ("UP".equals(onu.operationalState())) {
                onlineByPort.computeIfAbsent(onu.pon(), ignored -> new ArrayList<>()).add(onu);
            }
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(75).toNanos();
        try {
            for (String port : ports) {
                var online = onlineByPort.get(port);
                if (online == null) continue;
                String ponPrompt = prefix + "(config-pon-" + port + ")#";
                cli.command("interface epon " + port, ponPrompt, 3);
                for (var onu : online) {
                    if (System.nanoTime() >= deadline) return;
                    var signal = rx(cli.command("show onu " + onu.number() + " ctc opm_diag", ponPrompt, 3));
                    inventory.put(onu.index(), new ScannedOnu(onu.pon(), onu.number(), onu.description(),
                        onu.mac(), signal, onu.vlan(), onu.operationalState(), onu.serialNumber()));
                }
                cli.command("exit", prompt, 3);
            }
        } catch (IOException ex) {
            LoggerFactory.getLogger(VsolutionOnuDiscovery.class)
                .debug("Leitura óptica V-Solution interrompida após completar o inventário.", ex);
        }
    }

    record Configuration(List<String> ports, Map<String, String> macs, Map<String, String> descriptions,
                         Map<String, String> bindings, Map<String, Set<Integer>> pvids,
                         Map<String, Set<Integer>> profileVlans) {
        String vlan(String index) {
            var vlans = pvids.get(index);
            String profile = bindings.get(index);
            if (vlans == null && profile != null) vlans = profileVlans.get(profile);
            return vlans == null ? null : String.join(", ", vlans.stream().map(String::valueOf).toList());
        }
    }

    static Configuration parseConfiguration(String configuration) throws IOException {
        var ports = new LinkedHashSet<String>();
        var macs = new LinkedHashMap<String, String>();
        var descriptions = new HashMap<String, String>();
        var bindings = new HashMap<String, String>();
        var pvids = new HashMap<String, Set<Integer>>();
        var profileVlans = new HashMap<String, Set<Integer>>();
        String port = null;
        String profile = null;
        for (String line : configuration.lines().map(String::strip).toList()) {
            var portLine = PORT.matcher(line);
            var profileLine = PROFILE.matcher(line);
            if (portLine.matches()) {
                port = portLine.group(1);
                ports.add(port);
                profile = null;
            } else if (profileLine.matches()) {
                profile = profileLine.group(1);
                port = null;
            } else if (line.startsWith("!") || line.equals("exit") || line.startsWith("interface ")) {
                port = null;
                profile = null;
            } else if (port != null) {
                var mac = CONFIRMED.matcher(line);
                var description = DESCRIPTION.matcher(line);
                var binding = BINDING.matcher(line);
                var pvid = PVID.matcher(line);
                if (mac.matches()) macs.put(port + ":" + mac.group(2), mac.group(1).toLowerCase(Locale.ROOT));
                if (description.matches()) descriptions.put(port + ":" + description.group(1), description.group(2));
                if (binding.matches()) bindings.put(port + ":" + binding.group(1), binding.group(2));
                if (pvid.matches()) addVlan(pvids, port + ":" + pvid.group(1), pvid.group(2));
            } else if (profile != null) {
                var vlan = DEFAULT_VLAN.matcher(line);
                if (vlan.matches()) addVlan(profileVlans, profile, vlan.group(1));
            }
        }
        if (ports.isEmpty()) throw new IOException("Nenhuma interface EPON reconhecida na configuração.");
        return new Configuration(List.copyOf(ports), macs, descriptions, bindings, pvids, profileVlans);
    }

    private static void addVlan(Map<String, Set<Integer>> target, String key, String value) {
        if (!value.matches("[0-9]{1,4}")) return;
        int vlan = Integer.parseInt(value);
        if (vlan >= 1 && vlan <= 4094) target.computeIfAbsent(key, ignored -> new TreeSet<>()).add(vlan);
    }

    static List<ScannedOnu> merge(Configuration config, String port, String output) throws IOException {
        var result = new LinkedHashMap<String, ScannedOnu>();
        boolean header = false;
        boolean empty = false;
        for (String line : output.lines().map(String::strip).toList()) {
            if (EMPTY.matcher(line).matches()) {
                empty = true;
                continue;
            }
            if (!header) {
                header = HEADER.matcher(line).matches();
                continue;
            }
            if (line.isBlank() || line.matches("[- \\t]+")) continue;
            var row = ROW.matcher(line);
            if (!row.matches() || !port.equals(row.group(1))) throw new IOException("Linha de ONU incompatível na PON " + port + ".");
            String number = row.group(2);
            String index = port + ":" + number;
            String state = switch (row.group(3).toLowerCase(Locale.ROOT)) {
                case "online" -> "UP";
                case "offline" -> "DOWN";
                default -> null;
            };
            String description = row.group(5);
            if (description == null || description.equalsIgnoreCase("N/A")) description = config.descriptions().get(index);
            var onu = new ScannedOnu(port, number, description, row.group(4).toLowerCase(Locale.ROOT),
                null, config.vlan(index), state, null);
            if (result.putIfAbsent(index, onu) != null) throw new IOException("ID de ONU duplicado na PON " + port + ".");
        }
        if ((!header && !empty) || (empty && !result.isEmpty())) throw new IOException("Cabeçalho do inventário ausente na PON " + port + ".");
        config.macs().forEach((index, mac) -> {
            if (index.startsWith(port + ":")) {
                result.putIfAbsent(index, new ScannedOnu(port, index.substring(port.length() + 1),
                    config.descriptions().get(index), mac, null, config.vlan(index), null, null));
            }
        });
        return List.copyOf(result.values());
    }

    static BigDecimal rx(String output) {
        var match = RX.matcher(output);
        return match.find() ? new BigDecimal(match.group(1)) : null;
    }

    private static String model(String output) {
        var match = MODEL.matcher(output);
        return match.find() ? match.group(1).strip() : null;
    }
}
