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
    private static final Pattern PORT = Pattern.compile("(?im)^\\h*gpon-([0-9]{1,3})\\h+(?:up|down)\\h+(?:up|down)\\b");
    private static final Pattern OPTICAL_MODULE = Pattern.compile(
        "(?im)^\\h*gpon-([0-9]{1,3})\\h+-?[0-9.]+\\h*c\\h+[0-9.]+\\h*v\\b");
    private static final Pattern ONU_HEADER = Pattern.compile("(?im)^.*Link active\\h+Serial Number.*$");
    private static final Pattern ONU_ROW = Pattern.compile(
        "(?i)^(?:(.*?)\\h+)?([0-9]{1,3})/([0-9]{1,3})\\h+(UP|DOWN)\\h+([a-z0-9]{8,64})(?:\\h+.*)?$");
    private static final Pattern FREE_HEADER = Pattern.compile("(?im)^\\h*=+\\h*Free ONU IDs for link ([0-9]+)\\h*=+\\h*$");
    private static final Pattern STATUS = Pattern.compile(
        "(?im)^\\h*([0-9]+/[0-9]+)\\h+UP\\h+(?:Enabled|Disabled)\\h+(?:-?[0-9.,]+\\h+dBm|N/A|-)\\h+(-?[0-9.,]+)\\h+dBm\\b");
    private static final Pattern BRIDGE_VLAN = Pattern.compile(
        "(?im)^\\h*([0-9]{1,4})\\h+[^\\r\\n]*?\\h+Downlink\\h+\\S+\\h+gpononu/([0-9]{1,3})/([0-9]{1,3})(?=\\h|$)");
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
        try (var link = ssh.connect(host.ip(), connection); var cli = link.digistarOlt()) {
            var current = onus(port, cli.read("onu showall " + port), cli.read("onu show " + port)).stream()
                .filter(onu -> number.equals(onu.number())).findFirst()
                .orElseThrow(() -> new IOException("A ONU já não consta nesta posição. Atualize a OLT."));
            current.verifyIdentity(serial, mac);
            progress.accept("Removendo a ONU na Digistar.");
            cli.deleteOnu(port + "/" + number, connection.password());
            progress.accept("Conferindo os IDs provisionados na porta GPON.");
            if (onus(port, cli.read("onu showall " + port), cli.read("onu show " + port)).stream()
                    .anyMatch(onu -> number.equals(onu.number()))) {
                throw new IOException("A ONU continua cadastrada na porta GPON.");
            }
        }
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

        var vlans = bridgeVlans(cli.read("bridge show"));
        var inventory = new ArrayList<ScannedOnu>();
        for (String port : ports) {
            var onus = onus(port, cli.read("onu showall " + port), cli.read("onu show " + port));
            if (!onus.isEmpty()) active.add(port);
            for (var onu : onus) {
                inventory.add(new ScannedOnu(onu.pon(), onu.number(), onu.description(), onu.mac(), onu.rx(),
                    vlans.get(onu.index()), onu.operationalState(), onu.serialNumber()));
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
                    onu.vlan(), onu.operationalState(), onu.serialNumber()));
                enriched++;
            }
        } catch (IOException ex) {
            // The provisioned inventory is complete even when the SSH channel fails during optional queries.
        }
        result.addAll(inventory.subList(enriched, inventory.size()));
        return new OltReading(List.copyOf(result), ports.size(), model, active.size(), List.copyOf(ports));
    }

    static Map<String, String> bridgeVlans(String output) {
        var byOnu = new HashMap<String, SortedSet<Integer>>();
        var row = BRIDGE_VLAN.matcher(output);
        while (row.find()) {
            int vlan = Integer.parseInt(row.group(1));
            if (vlan < 1 || vlan > 4094) continue;
            String index = row.group(2) + ":" + row.group(3);
            byOnu.computeIfAbsent(index, ignored -> new TreeSet<>()).add(vlan);
        }
        var result = new HashMap<String, String>();
        byOnu.forEach((index, vlans) -> result.put(index, vlans.stream().map(String::valueOf)
            .collect(java.util.stream.Collectors.joining(", "))));
        return result;
    }

    static List<ScannedOnu> onus(String port, String table, String availability) throws IOException {
        var free = FREE_HEADER.matcher(availability);
        if (!free.find() || !free.group(1).equals(port)) throw new IOException("Lista de IDs livres Digistar inválida.");
        var allocated = new HashSet<String>();
        for (int i = 1; i <= 128; i++) allocated.add(Integer.toString(i));
        for (String line : availability.substring(free.end()).lines().map(String::strip).toList()) {
            if (line.matches("(?i)^Link\\h+[0-9]+\\h*:.*")) break;
            if (line.isBlank()) continue;
            if (!line.matches("[0-9]+(?:\\h+[0-9]+)*")) throw new IOException("Lista de IDs livres Digistar incompleta.");
            for (String id : line.split("\\h+")) {
                if (!allocated.remove(id)) throw new IOException("ID livre Digistar inválido.");
            }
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
