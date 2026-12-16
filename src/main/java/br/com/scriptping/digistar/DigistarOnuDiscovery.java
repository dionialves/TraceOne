package br.com.scriptping.digistar;

import br.com.scriptping.equipment.EquipmentProvider.Connection;
import br.com.scriptping.fiber.OltReading;
import br.com.scriptping.fiber.ScannedOnu;
import br.com.scriptping.hosts.HostConnections;
import br.com.scriptping.hosts.HostRepository;
import br.com.scriptping.ubiquiti.UbiquitiSsh;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class DigistarOnuDiscovery {
    public static final int MIN_GEM_PORT = 501;
    private static final Pattern PORT = Pattern.compile("(?im)^\\h*gpon-([0-9]{1,3})\\h+(?:up|down)\\h+(?:up|down)\\b");
    private static final Pattern OPTICAL_MODULE = Pattern.compile(
        "(?im)^\\h*gpon-([0-9]{1,3})\\h+-?[0-9.]+\\h*c\\h+[0-9.]+\\h*v\\b");
    private static final Pattern ONU_HEADER = Pattern.compile("(?im)^.*Link active\\h+Serial Number.*$");
    private static final Pattern ONU_ROW = Pattern.compile(
        "(?i)^(?:(.*?)\\h+)?([0-9]{1,3})/([0-9]{1,3})\\h+(UP|DOWN)\\h+([a-z0-9]{8,64})(?:\\h+.*)?$");
    private static final Pattern FREE_HEADER = Pattern.compile("(?im)^\\h*=+\\h*Free ONU IDs for link ([0-9]+)\\h*=+\\h*$");
    private static final Pattern STATUS = Pattern.compile(
        "(?im)^\\h*([0-9]+/[0-9]+)\\h+UP\\h+(?:Enabled|Disabled)\\h+(?:-?[0-9.,]+\\h+dBm|N/A|-)\\h+(-?[0-9.,]+)\\h+dBm\\b");
    private static final Pattern BRIDGE_HEADER = Pattern.compile("(?im)^\\h*VLAN\\b[^\\r\\n]*\\bBRIDGE\\b[^\\r\\n]*");
    private static final Pattern BRIDGE_VLAN = Pattern.compile(
        "(?im)^\\h*([0-9]{1,4})\\h+[^\\r\\n]*?\\h+Downlink\\h+(\\S+)\\h+gpononu/([0-9]{1,3})/([0-9]{1,3})(?=\\h|$)[^\\r\\n]*");
    private static final Pattern MODEL = Pattern.compile("(?i)\\bDOLT[- ]?([0-9]{4,5})\\b");
    private final Semaphore slots = new Semaphore(2);
    private final HostRepository hosts;
    private final HostConnections settings;
    private final UbiquitiSsh ssh;

    public DigistarOnuDiscovery(HostRepository hosts, HostConnections settings, UbiquitiSsh ssh) {
        this.hosts = hosts;
        this.settings = settings;
        this.ssh = ssh;
    }

    public OltReading discover(String id, HostRepository.Credentials credentials) {
        return discover(id, credentials, null);
    }

    public OltReading discover(String id, HostRepository.Credentials credentials, java.util.function.Consumer<String> progress) {
        var host = hosts.target(id);
        Connection connection;
        try {
            connection = settings.requireSsh(host, credentials);
        } catch (IllegalStateException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, ex.getMessage(), ex);
        }
        if (!slots.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Há outras OLTs Digistar em escaneamento. Tente novamente.");
        }
        try (var link = ssh.connect(host.ip(), connection); var cli = progress == null ? link.digistarOlt() : link.digistarOlt(progress)) {
            return collect(cli);
        } catch (java.io.UncheckedIOException | java.util.concurrent.CancellationException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw failed(ex);
        } catch (Exception ex) {
            throw failed(ex);
        } finally {
            slots.release();
        }
    }

    public void deleteOnu(String id, HostRepository.Credentials credentials, String port, String number,
                          String serial, String mac, java.util.function.Consumer<String> progress) throws Exception {
        if (!port.matches("[0-9]{1,3}") || !number.matches("[0-9]{1,3}")) throw new IOException("Posição GPON inválida.");
        var host = hosts.target(id);
        var connection = settings.requireSsh(host, credentials);
        try (var link = ssh.connect(host.ip(), connection); var cli = link.digistarOlt(progress)) {
            var current = readPort(cli, port).stream().filter(onu -> number.equals(onu.number())).findFirst();
            if (current.isEmpty()) {
                progress.accept("A ONU já está desautorizada nesta posição na Digistar.");
                return;
            }
            current.get().verifyIdentity(serial, mac);
            String bridgeTable = cli.read("bridge show");
            validateBridgeTable(bridgeTable);
            var bridges = onuBridges(bridgeTable, port, number);
            for (String bridge : bridges) {
                cli.deleteBridge(bridge, connection.password());
            }
            progress.accept("Removendo a ONU na Digistar.");
            cli.deleteOnu(port + "/" + number, connection.password());
        }
    }

    public record Authorization(int number, String gemPort, boolean changed) {}

    public Authorization authorizeOnu(String id, HostRepository.Credentials credentials, String port, Integer number,
                            String serial, Integer gemPort, int vlan, java.util.function.Consumer<String> progress) throws Exception {
        var host = hosts.target(id);
        var connection = settings.requireSsh(host, credentials);
        try (var link = ssh.connect(host.ip(), connection); var cli = link.digistarOlt(progress)) {
            var provisioned = readPort(cli, port);
            var existing = provisioned.stream().filter(onu -> serial.equalsIgnoreCase(onu.serialNumber())).findFirst();
            var occupied = new HashSet<Integer>();
            for (var onu : provisioned) occupied.add(Integer.parseInt(onu.number()));

            int selected;
            if (existing.isPresent()) {
                selected = Integer.parseInt(existing.get().number());
                if (number != null && number != selected) {
                    throw new IOException("A ONU já está autorizada na posição " + port + "/" + selected + ".");
                }
            } else if (number != null) {
                if (occupied.contains(number)) throw new IOException("A posição informada está ocupada por outra ONU.");
                selected = number;
            } else {
                selected = java.util.stream.IntStream.rangeClosed(1, 128)
                    .filter(candidate -> !occupied.contains(candidate)).findFirst()
                    .orElseThrow(() -> new IOException("A PON Digistar não tem números de ONU livres."));
            }

            String bridgeTable = existing.isPresent() || gemPort == null ? cli.read("bridge show") : null;
            if (existing.isPresent()) {
                validateBridgeTable(bridgeTable);
                String configuredGemPorts = bridgeGemPorts(bridgeTable).get(port + ":" + selected);
                if (hasBridge(bridgeTable, port, selected, vlan, gemPort)) {
                    progress.accept("A ONU já está autorizada na posição " + port + "/" + selected
                        + " com a bridge solicitada.");
                    return new Authorization(selected, configuredGemPorts, false);
                }
                if (configuredGemPorts != null) {
                    throw new IOException("A ONU já tem bridge na posição " + port + "/" + selected
                        + " com GEM Port " + configuredGemPorts + ". A configuração difere da VLAN"
                        + (gemPort == null ? " informada." : " ou da GEM Port " + gemPort + " informada.")
                        + " Desautorize a ONU antes de autorizar com a nova configuração.");
                }
            }

            int selectedGem = gemPort != null ? gemPort : freeGemPort(port, bridgeTable);
            if (existing.isEmpty()) cli.setOnu(port + "/" + selected, serial, connection.password());
            cli.addBridge(port, selected, selectedGem, vlan, connection.password());
            String configuredBridges = cli.read("bridge show");
            validateBridgeTable(configuredBridges);
            if (!hasBridge(configuredBridges, port, selected, vlan, selectedGem)) {
                throw new IOException("A Digistar não confirmou a bridge da ONU " + port + "/" + selected
                    + " na VLAN " + vlan + " com GEM Port " + selectedGem + ". Confira a OLT antes de tentar novamente.");
            }
            return new Authorization(selected, bridgeGemPorts(configuredBridges).get(port + ":" + selected), true);
        }
    }

    static boolean hasBridge(String output, String port, int number, int vlan, Integer gemPort) {
        String prefix = "gpon-" + port + "-" + number + "-";
        var row = BRIDGE_VLAN.matcher(output);
        while (row.find()) {
            String name = row.group(2);
            if (port.equals(row.group(3)) && Integer.toString(number).equals(row.group(4))
                && Integer.toString(vlan).equals(row.group(1)) && name.startsWith(prefix)
                && DigistarCli.BRIDGE_NAME.matcher(name).matches()
                && (gemPort == null || name.startsWith(prefix + gemPort + "-"))) return true;
        }
        return false;
    }

    public String readOpticalPower(String id, HostRepository.Credentials credentials, String port, String number,
                                   String serial, String mac) {
        if (!port.matches("[0-9]{1,3}") || !number.matches("[0-9]{1,3}")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Posição GPON inválida. Atualize a OLT.");
        }
        var host = hosts.target(id);
        try (var link = ssh.connect(host.ip(), settings.requireSsh(host, credentials)); var cli = link.digistarOlt()) {
            findAt(cli, port, number).verifyIdentity(serial, mac);
            String output = cli.read("onu status " + port + "/" + number);
            String configuration;
            try {
                configuration = gemPortConfiguration(cli.read("bridge show"), port, number);
            } catch (IOException ex) {
                configuration = "Falha ao consultar a configuração de GEM Port na OLT.";
            }
            return output + "\n\nConfiguração de GEM Port\n" + configuration;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Consulta de potência interrompida.", ex);
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                ex instanceof IOException ? ex.getMessage() : "Não foi possível consultar a potência na OLT Digistar.", ex);
        }
    }

    private static List<ScannedOnu> readPort(DigistarCli.OltShell cli, String port) throws Exception {
        return onus(port, cli.read("onu showall " + port), cli.read("onu show " + port));
    }

    private static ScannedOnu findAt(DigistarCli.OltShell cli, String port, String number) throws Exception {
        return readPort(cli, port).stream().filter(onu -> number.equals(onu.number())).findFirst()
            .orElseThrow(() -> new IOException("ONU não encontrada na posição informada. Atualize a OLT."));
    }

    private static ResponseStatusException failed(Exception cause) {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY,
            "Falha ao ler o inventário SSH da OLT Digistar. Confira o acesso e a versão do firmware. Os dados anteriores foram preservados.", cause);
    }

    static OltReading collect(DigistarCli.OltShell cli) throws Exception {
        var ports = new LinkedHashSet<String>();
        var active = new HashSet<String>();
        var portRows = PORT.matcher(cli.read("port status"));
        while (portRows.find()) {
            ports.add(portRows.group(1));
        }
        if (ports.isEmpty()) throw new IOException("A resposta não identificou portas GPON Digistar.");

        String bridgeTable = cli.read("bridge show");
        var vlans = bridgeVlans(bridgeTable);
        var gemPorts = bridgeGemPorts(bridgeTable);
        var inventory = new ArrayList<ScannedOnu>();
        for (String port : ports) {
            var onus = onus(port, cli.read("onu showall " + port), cli.read("onu show " + port));
            if (!onus.isEmpty()) active.add(port);
            for (var onu : onus) {
                inventory.add(new ScannedOnu(onu.pon(), onu.number(), onu.description(), onu.mac(), onu.rx(),
                    vlans.get(onu.index()), onu.operationalState(), onu.serialNumber(), gemPorts.get(onu.index()), null));
            }
        }
        String model = null;
        var result = new ArrayList<ScannedOnu>(inventory.size());
        int enriched = 0;
        try {
            var modules = OPTICAL_MODULE.matcher(cli.read("olt show all"));
            while (modules.find()) {
                if (ports.contains(modules.group(1))) active.add(modules.group(1));
            }
            var version = MODEL.matcher(cli.read("show version"));
            if (version.find()) model = "DOLT " + version.group(1);
            long deadline = System.nanoTime() + Duration.ofSeconds(75).toNanos();
            for (var onu : inventory) {
                if (System.nanoTime() >= deadline) break;
                BigDecimal signal = null;
                if ("UP".equals(onu.operationalState())) {
                    String address = onu.pon() + "/" + onu.number();
                    signal = signal(address, cli.read("onu status " + address));
                }
                result.add(new ScannedOnu(onu.pon(), onu.number(), onu.description(), onu.mac(), signal,
                    onu.vlan(), onu.operationalState(), onu.serialNumber(), onu.gemPort(), null));
                enriched++;
            }
        } catch (IOException ex) {
            // The provisioned inventory is complete even when the SSH channel fails during optional queries.
        }
        result.addAll(inventory.subList(enriched, inventory.size()));
        return new OltReading(List.copyOf(result), ports.size(), model, active.size(), List.copyOf(ports));
    }

    static Set<String> onuBridges(String output, String port, String number) {
        var names = new LinkedHashSet<String>();
        String prefix = "gpon-" + port + "-" + number + "-";
        var row = BRIDGE_VLAN.matcher(output);
        while (row.find()) {
            String name = row.group(2);
            if (name.startsWith(prefix) && DigistarCli.BRIDGE_NAME.matcher(name).matches()) {
                names.add(name);
            }
        }
        return names;
    }

    static Map<String, String> bridgeVlans(String output) {
        var byOnu = new HashMap<String, SortedSet<Integer>>();
        var row = BRIDGE_VLAN.matcher(output);
        while (row.find()) {
            int vlan = Integer.parseInt(row.group(1));
            if (vlan < 1 || vlan > 4094) continue;
            String index = row.group(3) + ":" + row.group(4);
            byOnu.computeIfAbsent(index, ignored -> new TreeSet<>()).add(vlan);
        }
        var result = new HashMap<String, String>();
        byOnu.forEach((index, vlans) -> result.put(index, vlans.stream().map(String::valueOf)
            .collect(java.util.stream.Collectors.joining(", "))));
        return result;
    }

    static Map<String, String> bridgeGemPorts(String output) {
        var byOnu = new HashMap<String, SortedSet<String>>();
        var row = BRIDGE_VLAN.matcher(output);
        while (row.find()) {
            String name = row.group(2);
            String port = row.group(3);
            String number = row.group(4);
            if (DigistarCli.BRIDGE_NAME.matcher(name).matches() && name.startsWith("gpon-" + port + "-" + number + "-")) {
                byOnu.computeIfAbsent(port + ":" + number,
                    ignored -> new TreeSet<>(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder())))
                    .add(name.split("-")[3]);
            }
        }
        var result = new HashMap<String, String>();
        byOnu.forEach((index, ports) -> result.put(index, String.join(", ", ports)));
        return result;
    }

    static String gemPortConfiguration(String output, String port, String number) throws IOException {
        var header = BRIDGE_HEADER.matcher(output);
        if (!header.find()) throw new IOException("Tabela de bridges Digistar inválida.");
        var rows = new ArrayList<String>();
        var row = BRIDGE_VLAN.matcher(output);
        while (row.find()) {
            if (port.equals(row.group(3)) && number.equals(row.group(4))) rows.add(row.group());
        }
        if (rows.isEmpty()) return "Nenhuma bridge GPON configurada para a ONU.";
        String gemPorts = bridgeGemPorts(output).getOrDefault(port + ":" + number, "Não identificada");
        return "GEM Port: " + gemPorts + "\n" + header.group() + "\n" + String.join("\n", rows);
    }

    private static void validateBridgeTable(String output) throws IOException {
        if (!BRIDGE_HEADER.matcher(output).find()) {
            throw new IOException("Tabela de bridges Digistar inválida.");
        }
    }

    static int freeGemPort(String port, String output) throws IOException {
        validateBridgeTable(output);
        var used = new HashSet<Integer>();
        var row = BRIDGE_VLAN.matcher(output);
        while (row.find()) {
            if (!port.equals(row.group(3))) continue;
            String name = row.group(2);
            if (!DigistarCli.BRIDGE_NAME.matcher(name).matches()) {
                throw new IOException("Não foi possível identificar a GEM Port da bridge " + name + ".");
            }
            used.add(Integer.parseInt(name.split("-")[3]));
        }
        int candidate = MIN_GEM_PORT;
        while (used.contains(candidate)) candidate++;
        return candidate;
    }

    private static Set<String> freeOnuIds(String port, String availability) throws IOException {
        var free = FREE_HEADER.matcher(availability);
        if (!free.find() || !free.group(1).equals(port)) throw new IOException("Lista de IDs livres Digistar inválida.");
        var ids = new HashSet<String>();
        for (String line : availability.substring(free.end()).lines().map(String::strip).toList()) {
            if (line.matches("(?i)^Link\\h+[0-9]+\\h*:.*")) break;
            if (line.isBlank()) continue;
            if (!line.matches("[0-9]+(?:\\h+[0-9]+)*")) throw new IOException("Lista de IDs livres Digistar incompleta.");
            for (String id : line.split("\\h+")) {
                if (!id.matches("[1-9][0-9]{0,2}") || Integer.parseInt(id) > 128 || !ids.add(id)) {
                    throw new IOException("ID livre Digistar inválido.");
                }
            }
        }

        return ids;
    }

    static List<ScannedOnu> onus(String port, String table, String availability) throws IOException {
        var free = freeOnuIds(port, availability);
        var allocated = new HashSet<String>();
        for (int i = 1; i <= 128; i++) {
            String id = Integer.toString(i);
            if (!free.contains(id)) allocated.add(id);
        }
        var header = ONU_HEADER.matcher(table);
        boolean hasHeader = header.find();
        if (!hasHeader && !allocated.isEmpty()) throw new IOException("Cabeçalho da lista de ONUs Digistar ausente.");
        var result = new ArrayList<ScannedOnu>();
        if (hasHeader) {
            for (String line : table.substring(header.end()).lines().map(String::strip).toList()) {
                if (line.isBlank() || line.matches("[-= ]+")) continue;
                var row = ONU_ROW.matcher(line);
                if (!row.matches() || !port.equals(row.group(2)) || !allocated.remove(row.group(3))) {
                    throw new IOException("Lista de ONUs Digistar incompatível com os IDs provisionados.");
                }
                String alias = row.group(1);
                if (alias != null && (alias.isBlank() || alias.matches("[0-9]+"))) alias = null;
                result.add(new ScannedOnu(port, row.group(3), alias, null, null, null,
                    row.group(4).toUpperCase(Locale.ROOT), row.group(5)));
            }
        }
        if (!allocated.isEmpty()) throw new IOException("Lista de ONUs Digistar incompleta.");
        return result;
    }

    static BigDecimal signal(String address, String output) {
        var row = STATUS.matcher(output);
        if (!row.find() || !row.group(1).equals(address)) return null;
        return new BigDecimal(row.group(2).replace(',', '.'));
    }
}
