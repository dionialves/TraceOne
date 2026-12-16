package br.com.scriptping.vsolution;

import br.com.scriptping.fiber.OltReading;
import br.com.scriptping.fiber.OnuChangeSession;
import static br.com.scriptping.fiber.FiberInventory.VSOLUTION_DESCRIPTION_LIMIT;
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
    private static final Configuration EMPTY_CONFIGURATION = new Configuration(
        List.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
    private static final String AUTH_INFO_COMMAND = "show onu auth-info";
    private static final Duration AUTH_CONFIRMATION_LIMIT = Duration.ofMinutes(1);
    private static final Duration AUTH_CONFIRMATION_INTERVAL = Duration.ofSeconds(5);
    private static final Pattern PORT = Pattern.compile("interface epon (\\d{1,3}/\\d{1,3})");
    private static final String MAC = "(?:[0-9a-f]{2}:){5}[0-9a-f]{2}";
    private static final Pattern CONFIRMED_MAC_MODE = Pattern.compile("(?i)confirm onu mac (" + MAC + ") onuid (\\d{1,5})\\h+auth-mode\\h+mac");
    private static final Pattern CONFIRMED = Pattern.compile("(?i)confirm onu mac (" + MAC + ") onuid (\\d{1,5})(?: .*)?");
    private static final Pattern DESCRIPTION = Pattern.compile("onu (\\d{1,5}) description (.+)");
    private static final Pattern BINDING = Pattern.compile("onu (\\d{1,5}) profile srv id (\\d+)");
    private static final Pattern PVID = Pattern.compile("onu (\\d{1,5}) ctc eth \\d+ vlan pvid (\\d+)(?: .*)?");
    private static final Pattern PROFILE = Pattern.compile("profile srv id (\\d+)");
    private static final Pattern DEFAULT_VLAN = Pattern.compile("modify ctc eth (?:all|\\d+) vlan default (\\d+)(?: .*)?");
    private static final Pattern EMPTY = Pattern.compile("(?i)^no (?:authenticated |authorized )?onus?(?: (?:found|registered))?[.!]?$");
    private static final Pattern HEADER = Pattern.compile("(?i)^ONU-ID\\h+LLID\\h+Status\\h+MAC\\h+Address\\b.*");
    private static final Pattern ROW = Pattern.compile("(?i)^EPON(\\d+/\\d+):(\\d{1,5})\\h+\\S+\\h+(\\S+)\\h+("
        + MAC + ")\\h+\\S+\\h+(?:(.*?)\\h{2,})?(\\S+)\\h+(Auth|Unauth)\\h+.*$");
    private static final Pattern AUTH_COLUMNS = Pattern.compile("(?i)\\bDescription\\h+(Type)\\h+(Authflag)\\b");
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
        return discover(id, credentials, null);
    }

    public OltReading discover(String id, HostRepository.Credentials credentials, java.util.function.Consumer<String> progress) {
        var host = hosts.target(id);
        var connection = connections.require(host, credentials);
        try (var cli = telnet.open(host.ip(), connection, 30)) {
            if (progress != null) cli.logCommands(progress);
            String prompt = cli.enterConfiguration(connection);
            var config = parseScanConfiguration(VsolutionTelnet.configuration(cli.command("show running-config", prompt)));
            String model = model(cli.command("show version", prompt));
            String prefix = prompt.substring(0, prompt.length() - "(config)#".length());
            var inventory = new LinkedHashMap<String, ScannedOnu>();
            int active = 0;
            // Only update persistent inventory after every PON has returned a valid table.
            for (String port : config.ports()) {
                String ponPrompt = prefix + "(config-pon-" + port + ")#";
                cli.command("interface epon " + port, ponPrompt);
                var onus = scanPort(config, port, cli.command(AUTH_INFO_COMMAND, ponPrompt));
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

    public String readOpticalPower(String id, HostRepository.Credentials credentials, String port,
                                   String number, String serial, String mac) {
        if (!PORT.matcher("interface epon " + port).matches() || !number.matches("[0-9]{1,5}")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "ONU sem posição EPON válida. Atualize a OLT.");
        }
        var host = hosts.target(id);
        var connection = connections.require(host, credentials);
        try (var cli = telnet.open(host.ip(), connection, 20)) {
            String prompt = cli.enterConfiguration(connection);
            String prefix = prompt.substring(0, prompt.length() - "(config)#".length());
            String ponPrompt = prefix + "(config-pon-" + port + ")#";
            cli.command("interface epon " + port, ponPrompt);
            var current = merge(EMPTY_CONFIGURATION, port, cli.command(AUTH_INFO_COMMAND, ponPrompt)).stream()
                .filter(onu -> number.equals(onu.number())).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ONU não encontrada na OLT."));
            current.verifyIdentity(serial, mac);
            String output = cli.command(opticalCommand(number), ponPrompt).strip();
            return output.isEmpty() ? "A OLT não retornou informações ópticas para esta ONU." : output;
        } catch (OnuChangeSession.SafeFailure ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, ex.getMessage(), ex);
        } catch (IOException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Falha ao consultar a potência na V-Solution.", ex);
        }
    }

    public String authorizeOnu(String id, HostRepository.Credentials credentials, String port,
                               String mac, String description, int vlan,
                               java.util.function.Consumer<String> progress, Runnable checkCancellation)
            throws IOException, InterruptedException {
        if (!PORT.matcher("interface epon " + port).matches()
            || !mac.matches("(?i)" + MAC)
            || !description.matches("[a-zA-Z0-9@._+-]{1," + VSOLUTION_DESCRIPTION_LIMIT + "}")
            || vlan < 1 || vlan > 4094) {
            throw new IOException("Parâmetros inválidos para autorização EPON.");
        }

        var host = hosts.target(id);
        var connection = connections.require(host, credentials);
        progress.accept("Conectando via Telnet a " + host.ip() + ".");
        try (var cli = telnet.open(host.ip(), connection, 20)) {
            cli.logCommands(progress);
            String prompt = cli.enterConfiguration(connection);
            String prefix = prompt.substring(0, prompt.length() - "(config)#".length());
            String ponPrompt = prefix + "(config-pon-" + port + ")#";
            cli.command("interface epon " + port, ponPrompt);

            String number = authorizedNumber(port, mac, cli.command(AUTH_INFO_COMMAND, ponPrompt));
            if (number != null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Este MAC já está autorizado na PON " + port + " como ONU " + number + ".");
            }
            checked(cli, "onu mac-auth add " + mac, ponPrompt);
            progress.accept("# " + AUTH_INFO_COMMAND);
            long deadline = System.nanoTime() + AUTH_CONFIRMATION_LIMIT.toNanos();
            long nextQuery = System.nanoTime();
            while (number == null) {
                long wait = nextQuery - System.nanoTime();
                if (wait > 0) Thread.sleep(Duration.ofNanos(wait));
                checkCancellation.run();
                long remainingSeconds = Duration.ofNanos(deadline - System.nanoTime()).toSeconds();
                if (remainingSeconds < 1) {
                    throw new IOException("A OLT não confirmou a autorização desse MAC na PON em 1 minuto.");
                }
                nextQuery = System.nanoTime() + AUTH_CONFIRMATION_INTERVAL.toNanos();
                int timeout = (int) Math.min(remainingSeconds, AUTH_CONFIRMATION_INTERVAL.toSeconds());
                number = authorizedNumber(port, mac, cli.command(AUTH_INFO_COMMAND, ponPrompt, timeout, false));
            }

            var configuration = List.of(
                "onu " + number + " description " + description,
                "onu " + number + " ctc eth 1 vlan mode tag",
                "onu " + number + " ctc eth 1 vlan pvid " + vlan + " pri 0");
            if (!applyProvisioning(cli, prompt, ponPrompt, port, configuration)) {
                progress.accept("Configuração incompleta na OLT. Reaplicando a descrição e a VLAN após 5 segundos.");
                Thread.sleep(AUTH_CONFIRMATION_INTERVAL);
                checkCancellation.run();
                cli.command("interface epon " + port, ponPrompt);
                if (!number.equals(authorizedNumber(port, mac, cli.command(AUTH_INFO_COMMAND, ponPrompt)))) {
                    throw new IOException("O MAC autorizado não está mais na posição esperada da PON.");
                }
                if (!applyProvisioning(cli, prompt, ponPrompt, port, configuration)) {
                    throw new IOException("O MAC foi autorizado, mas a OLT não confirmou a descrição, o modo tag e o PVID solicitados.");
                }
            }
            return number;
        }
    }

    private static boolean applyProvisioning(VsolutionTelnet.Session cli, String prompt, String ponPrompt,
                                             String port, List<String> configuration) throws IOException {
        for (String command : configuration) checked(cli, command, ponPrompt);
        checked(cli, "write", ponPrompt);
        cli.command("exit", prompt);
        String running = VsolutionTelnet.configuration(cli.command("show running-config", prompt));
        return hasPonConfiguration(running, port, configuration);
    }

    static boolean hasPonConfiguration(String running, String port, List<String> configuration) {
        var missing = new HashSet<>(configuration);
        boolean selected = false;
        for (String raw : running.lines().toList()) {
            String line = raw.strip().replaceAll("\\h+", " ");
            if (line.startsWith("interface ") || line.startsWith("!") || line.equals("exit")) {
                selected = line.equals("interface epon " + port);
            } else if (selected) {
                missing.remove(line);
            }
        }
        return missing.isEmpty();
    }

    static String authorizedNumber(String port, String mac, String output) throws IOException {
        merge(EMPTY_CONFIGURATION, port, output);
        String number = null;
        boolean authorized = false;
        for (String line : authRows(output)) {
            var row = ROW.matcher(line);
            if (!row.matches() || !mac.equalsIgnoreCase(row.group(4))) continue;
            if (number != null) throw new IOException("O MAC aparece mais de uma vez na PON.");
            number = row.group(2);
            authorized = "Auth".equalsIgnoreCase(row.group(7));
        }
        return authorized ? number : null;
    }

    public void changeOnu(String id, HostRepository.Credentials credentials, String port, String number,
                          String serial, String mac, String description, java.util.function.Consumer<String> progress)
            throws IOException {
        try {
            withOnuChangeSession(id, credentials, progress,
                session -> session.change(port, number, serial, mac, description), false);
        } catch (IOException | RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IOException(ex);
        }
    }

    public void withOnuChangeSession(String id, HostRepository.Credentials credentials,
                                     java.util.function.Consumer<String> progress, OnuChangeSession.Work work)
            throws Exception {
        withOnuChangeSession(id, credentials, progress, work, true);
    }

    private void withOnuChangeSession(String id, HostRepository.Credentials credentials,
                                      java.util.function.Consumer<String> progress, OnuChangeSession.Work work,
                                      boolean batch) throws Exception {
        var host = hosts.target(id);
        var connection = connections.require(host, credentials);
        progress.accept("Conectando via Telnet a " + host.ip() + ".");
        try (var cli = telnet.open(host.ip(), connection, 20)) {
            cli.logCommands(progress);
            String prompt = cli.enterConfiguration(connection);
            String prefix = prompt.substring(0, prompt.length() - "(config)#".length());
            boolean[] inPon = {false};
            work.run((port, number, serial, mac, description) -> {
                if (!PORT.matcher("interface epon " + port).matches() || !number.matches("[0-9]{1,5}")
                    || (description != null && !description.matches("[a-zA-Z0-9@._+-]{1," + VSOLUTION_DESCRIPTION_LIMIT + "}"))) {
                    throw new IOException("Parâmetros inválidos para a configuração EPON.");
                }
                if (inPon[0]) {
                    cli.command("exit", prompt);
                    inPon[0] = false;
                }
                String ponPrompt = prefix + "(config-pon-" + port + ")#";
                String index = port + ":" + number;
                var config = description == null
                    ? parseConfiguration(VsolutionTelnet.configuration(cli.command("show running-config", prompt)))
                    : EMPTY_CONFIGURATION;
                cli.command("interface epon " + port, ponPrompt);
                String authInfo = cli.command(AUTH_INFO_COMMAND, ponPrompt);
                var current = merge(config, port, authInfo, description == null).stream()
                    .filter(onu -> index.equals(onu.index())).findFirst();
                try {
                    current.orElseThrow(() -> new OnuChangeSession.SafeFailure(
                        "A ONU já não consta nesta posição. Atualize a OLT.")).verifyIdentity(serial, mac);
                } catch (OnuChangeSession.SafeFailure ex) {
                    if (batch) cli.command("exit", prompt);
                    throw ex;
                }

                try {
                    if (description == null) {
                        String currentMac = current.orElseThrow().mac();
                        String configuredMac = config.macs().get(index);
                        if ((configuredMac != null && !currentMac.equals(configuredMac))
                            || authInfo.lines().map(String::strip).map(ROW::matcher).anyMatch(row ->
                                row.matches() && number.equals(row.group(2))
                                    && !currentMac.equalsIgnoreCase(row.group(4)))) {
                            throw new OnuChangeSession.SafeFailure("A posição da ONU contém MACs divergentes. Atualize a OLT.");
                        }
                        checked(cli, "no onu auth onuid " + number, ponPrompt);
                        String updatedAuthInfo = cli.command(AUTH_INFO_COMMAND, ponPrompt);
                        cli.command("exit", prompt);
                        String running = VsolutionTelnet.configuration(cli.command("show running-config", prompt));
                        var updatedConfig = parseConfiguration(running);
                        if (merge(updatedConfig, port, updatedAuthInfo, true).stream().anyMatch(onu -> index.equals(onu.index()))
                            || updatedConfig.descriptions().containsKey(index)
                            || updatedConfig.bindings().containsKey(index)
                            || updatedConfig.pvids().containsKey(index)
                            || hasPonConfiguration(running.toLowerCase(Locale.ROOT), port,
                                List.of("onu mac-auth add " + currentMac))) {
                            throw new IOException("A OLT ainda apresenta configuração da ONU após a desautorização.");
                        }
                        checked(cli, "write", prompt);
                    } else {
                        checked(cli, "onu " + number + " description " + description, ponPrompt);
                        checked(cli, "write", ponPrompt);
                        inPon[0] = true;
                    }
                } catch (IOException ex) {
                    if (!batch) throw ex;
                    throw new UnconfirmedDescriptionException(ex);
                }
            });
        }
    }

    public static final class UnconfirmedDescriptionException extends IOException {
        private UnconfirmedDescriptionException(IOException cause) {
            super("A configuração ativa pode ter sido alterada. Confira a OLT antes de gravar novamente.", cause);
        }
    }

    private static void checked(VsolutionTelnet.Session cli, String command, String prompt) throws IOException {
        if (Pattern.compile("(?im)^\\h*(?:%|error[: ]|failed|invalid|unknown command|incomplete|permission denied)")
                .matcher(cli.command(command, prompt)).find()) {
            throw new IOException("A V-Solution rejeitou a alteração ou o salvamento.");
        }
    }

    private static String opticalCommand(String number) {
        return "show onu " + number + " ctc opm_diag";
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
                    var signal = rx(cli.command(opticalCommand(onu.number()), ponPrompt, 3));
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
        return parseConfiguration(configuration, CONFIRMED);
    }

    static Configuration parseScanConfiguration(String configuration) throws IOException {
        return parseConfiguration(configuration, CONFIRMED_MAC_MODE);
    }

    private static Configuration parseConfiguration(String configuration, Pattern confirmation) throws IOException {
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
                var mac = confirmation.matcher(line);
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

    private static List<String> authRows(String output) {
        var lines = output.lines().map(String::strip).toList();
        for (String line : lines) {
            if (!HEADER.matcher(line).matches()) continue;
            var columns = AUTH_COLUMNS.matcher(line);
            if (!columns.find()) break;
            int typeColumn = columns.start(1);
            int authColumn = columns.start(2);
            return lines.stream().map(row -> {
                // Fixed-width firmware can fill Description up to the first character of Type.
                if (row.length() > authColumn
                    && (row.regionMatches(true, authColumn, "Auth ", 0, 5)
                        || row.regionMatches(true, authColumn, "Unauth ", 0, 7))) {
                    String separated = row.substring(0, typeColumn) + "  " + row.substring(typeColumn);
                    if (ROW.matcher(separated).matches()) return separated;
                }
                return row;
            }).toList();
        }
        return lines;
    }

    static List<ScannedOnu> scanPort(Configuration config, String port, String output) throws IOException {
        return merge(config, port, output).stream()
            .filter(onu -> onu.mac().equals(config.macs().get(onu.index())))
            .toList();
    }

    static List<ScannedOnu> merge(Configuration config, String port, String output) throws IOException {
        return merge(config, port, output, false);
    }

    private static List<ScannedOnu> merge(Configuration config, String port, String output,
                                          boolean includeConfiguredOnus) throws IOException {
        var result = new LinkedHashMap<String, ScannedOnu>();
        boolean header = false;
        boolean empty = false;
        for (String line : authRows(output)) {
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
            String mac = row.group(4).toLowerCase(Locale.ROOT);
            String state = switch (row.group(3).toLowerCase(Locale.ROOT)) {
                case "online" -> "UP";
                case "offline" -> "DOWN";
                default -> null;
            };
            // Some firmware reports provisioned ONUs as Unauth while offline.
            boolean confirmedInConfig = mac.equals(config.macs().get(index));
            if (!"Auth".equalsIgnoreCase(row.group(7))
                && !(confirmedInConfig && ("DOWN".equals(state) || includeConfiguredOnus))) continue;
            String description = row.group(5);
            if (description == null || description.equalsIgnoreCase("N/A")) description = config.descriptions().get(index);
            var onu = new ScannedOnu(port, number, description, mac,
                null, config.vlan(index), state, null);
            if (result.putIfAbsent(index, onu) != null) throw new IOException("ID de ONU duplicado na PON " + port + ".");
        }
        if ((!header && !empty) || (empty && !result.isEmpty())) throw new IOException("Cabeçalho do inventário ausente na PON " + port + ".");
        if (includeConfiguredOnus) {
            config.macs().forEach((index, mac) -> {
                if (index.startsWith(port + ":")) {
                    result.putIfAbsent(index, new ScannedOnu(port, index.substring(port.length() + 1),
                        config.descriptions().get(index), mac, null, config.vlan(index), null, null));
                }
            });
        }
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
