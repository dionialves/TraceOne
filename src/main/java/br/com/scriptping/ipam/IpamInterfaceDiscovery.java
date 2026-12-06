package br.com.scriptping.ipam;

import br.com.scriptping.cisco.CiscoCli;
import br.com.scriptping.datacom.DatacomCli;
import br.com.scriptping.digistar.DigistarCli;
import br.com.scriptping.equipment.EquipmentProvider.Connection;
import br.com.scriptping.hosts.HostConnections;
import br.com.scriptping.hosts.HostRepository;
import br.com.scriptping.mimosa.MimosaHttps;
import br.com.scriptping.swos.SwosHttp;
import br.com.scriptping.ubiquiti.UbiquitiSsh;
import br.com.scriptping.zabbix.Host;
import br.com.scriptping.vsolution.VsolutionTelnet;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;

@Service
class IpamInterfaceDiscovery {
    private static final Set<String> SUPPORTED = Set.of("MikroTik", "Mimosa", "Digistar", "Datacom", "Ubiquiti", "Cisco", SwosHttp.MANUFACTURER, VsolutionTelnet.MANUFACTURER);
    private static final IpPrefix IPV4_LINK_LOCAL = IpPrefix.parse("169.254.0.0/16");
    private static final IpPrefix IPV6_LINK_LOCAL = IpPrefix.parse("fe80::/10");
    private static final Logger LOG = LoggerFactory.getLogger(IpamInterfaceDiscovery.class);

    private final HostRepository hosts;
    private final HostConnections connections;
    private final UbiquitiSsh ssh;
    private final MimosaHttps mimosa;
    private final SwosHttp swos;
    private final VsolutionTelnet vsolution;
    private final ObjectMapper json;
    private final IpamAddressRepository addresses;
    private final TransactionTemplate transactions;
    private final IpamDiscoveryRules discoveryRules;
    private final Set<String> scanning = ConcurrentHashMap.newKeySet();

    IpamInterfaceDiscovery(HostRepository hosts, HostConnections connections, UbiquitiSsh ssh,
                           MimosaHttps mimosa, SwosHttp swos, VsolutionTelnet vsolution, ObjectMapper json, IpamAddressRepository addresses,
                           TransactionTemplate transactions, IpamDiscoveryRules discoveryRules) {
        this.hosts = hosts;
        this.connections = connections;
        this.ssh = ssh;
        this.mimosa = mimosa;
        this.swos = swos;
        this.vsolution = vsolution;
        this.json = json;
        this.addresses = addresses;
        this.transactions = transactions;
        this.discoveryRules = discoveryRules;
    }

    record Result(List<IpamAddressRepository.Discovered> rows, boolean ipv6Read, boolean zabbixFallback, boolean vlanRead,
                  Long inventoryReadAt, Set<String> observedInterfaces, List<String> physicalPorts) {
        Result(List<IpamAddressRepository.Discovered> rows, boolean ipv6Read, boolean zabbixFallback, boolean vlanRead) {
            this(rows, ipv6Read, zabbixFallback, vlanRead, null, Set.of(), List.of());
        }

        Result(List<IpamAddressRepository.Discovered> rows, boolean ipv6Read, boolean zabbixFallback) {
            this(rows, ipv6Read, zabbixFallback, true);
        }
    }

    static boolean supports(String manufacturer) {
        return SUPPORTED.contains(manufacturer);
    }

    static boolean missingCredentials(HostRepository.Credentials saved) {
        return saved == null || !StringUtils.hasText(saved.manufacturer())
            || !StringUtils.hasText(saved.login()) || !StringUtils.hasText(saved.encryptedPassword());
    }

    Result scan(String hostId) {
        return scan(hostId, false);
    }

    Result scanScheduled(String hostId) {
        return scan(hostId, true);
    }

    private Result scan(String hostId, boolean fallbackOnAuthFailure) {
        LOG.info("Descoberta de interfaces solicitada para o host {}", hostId);
        var saved = hosts.credentials(hostId);
        if (!scanning.add(hostId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Já existe uma descoberta em andamento para este host.");
        }
        try {
            if (missingCredentials(saved)) {
                return applyRules(zabbixAddress(hostId));
            }
            String manufacturer = saved.manufacturer();
            if (!supports(manufacturer)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Fabricante sem suporte ao escaneamento direto.");
            }
            var target = hosts.target(hostId);
            boolean routerOs = "MikroTik".equals(manufacturer);
            Connection credentials;
            try {
                credentials = routerOs ? connections.requireSsh(target, saved) : connections.require(target, saved);
            } catch (ResponseStatusException ex) {
                if (fallbackOnAuthFailure && ex.getStatusCode().equals(HttpStatus.CONFLICT)) return applyRules(zabbixAddress(hostId));
                throw ex;
            } catch (IllegalStateException ex) {
                if (fallbackOnAuthFailure) return applyRules(zabbixAddress(hostId));
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Não foi possível ler a senha cadastrada. Confira a chave de proteção do app ou informe a senha novamente no host.", ex);
            }
            String protocol = switch (manufacturer) {
                case SwosHttp.MANUFACTURER -> "HTTP";
                case "Mimosa" -> "HTTPS";
                case VsolutionTelnet.MANUFACTURER -> "Telnet";
                default -> "SSH";
            };
            LOG.info("Descoberta IPAM do host {} ({}): conectando via {} na porta {}", hostId, manufacturer, protocol, credentials.port());
            long startedAt = System.currentTimeMillis();
            Result result;
            try {
                result = switch (manufacturer) {
                    case SwosHttp.MANUFACTURER -> readSwos(target, credentials);
                    case "Mimosa" -> readMimosa(target, credentials);
                    case VsolutionTelnet.MANUFACTURER -> readVsolution(target, credentials);
                    default -> readSsh(target, manufacturer, credentials);
                };
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Descoberta interrompida.", ex);
            } catch (DigistarCli.InterfaceReadException ex) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, ex.getMessage(), ex);
            } catch (ResponseStatusException ex) {
                throw ex;
            } catch (Exception ex) {
                if (fallbackOnAuthFailure && (ex instanceof MimosaHttps.AuthenticationRejected || ex instanceof SwosHttp.AuthenticationRejected
                    || ex instanceof com.jcraft.jsch.JSchException && ex.getMessage() != null
                        && ex.getMessage().startsWith("Auth fail for methods '"))) {
                    return applyRules(zabbixAddress(hostId));
                }
                if (routerOs) {
                    throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "Falha ao ler os endereços ou VLANs via SSH na porta " + credentials.port()
                            + ". Verifique o acesso e as permissões do RouterOS.", ex);
                }
                if (ex instanceof IllegalArgumentException) {
                    throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "A resposta de " + manufacturer + " não pôde ser interpretada. Confira o modelo e a versão do firmware.");
                }
                if ("Digistar".equals(manufacturer) && ex instanceof com.jcraft.jsch.JSchException) {
                    throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                        "Não foi possível estabelecer a sessão SSH com a Digistar na porta " + credentials.port()
                            + ". Confira o acesso a partir do servidor TraceOne.", ex);
                }
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "Falha ao ler endereços ou VLANs de " + manufacturer + " via " + protocol + " na porta "
                        + credentials.port() + ". Verifique a conexão, as credenciais e as permissões de consulta.");
            }
            // The V-Solution configuration lists configured addresses only, so it cannot prove an address was removed.
            if (VsolutionTelnet.MANUFACTURER.equals(manufacturer)) return applyRules(result);
            var observedInterfaces = result.rows().stream().map(IpamAddressRepository.Discovered::interfaceName)
                .collect(Collectors.toUnmodifiableSet());
            return applyRules(new Result(result.rows(), result.ipv6Read(), false, result.vlanRead(),
                "Mimosa".equals(manufacturer) ? null : startedAt, observedInterfaces, result.physicalPorts()));
        } finally {
            scanning.remove(hostId);
        }
    }

    private Result applyRules(Result result) {
        var configuration = discoveryRules.configuration();
        if (configuration.rules().isEmpty()) return result;
        var rows = result.rows().stream()
            .filter(row -> !configuration.excludes(row))
            .toList();
        return new Result(rows, result.ipv6Read(), result.zabbixFallback(), result.vlanRead(),
            result.inventoryReadAt(), result.observedInterfaces(), result.physicalPorts());
    }

    private Result zabbixAddress(String hostId) {
        String ip = hosts.require(hostId).ip();
        IpPrefix address;
        try {
            address = IpPrefix.addressOf(ip == null ? "" : ip.strip());
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "O host não possui um endereço IP válido cadastrado no Zabbix.", ex);
        }
        if (IPV4_LINK_LOCAL.contains(address)) return new Result(List.of(), false, true);
        var row = new IpamAddressRepository.Discovered(hostId, "Interface Zabbix",
            address.addressText(address.network()), address.bits(), null, null, null);
        return new Result(List.of(row), false, true);
    }

    boolean hasRemovableRecords(String hostId, Result result) {
        return addresses.hasRemovableRecords(hostId, result, discoveryRules.configuration());
    }

    IpamAddressRepository.DiscoveryImport include(String hostId, List<IpamAddressRepository.Discovered> rows, Result result) {
        return transactions.execute(status ->
            addresses.includeDiscovered(hostId, rows, result, discoveryRules.configuration()));
    }

    private Result readSsh(Host host, String manufacturer, Connection credentials) throws Exception {
        try (var link = "Cisco".equals(manufacturer) ? ssh.connectCisco(host.ip(), credentials) : ssh.connect(host.ip(), credentials)) {
            return switch (manufacturer) {
                case "Cisco" -> readCisco(host.id(), link);
                case "Datacom" -> readDatacom(host.id(), link);
                case "Digistar" -> {
                    var rows = EquipmentAddressReaders.digistar(link.digistarAddresses());
                    yield result(host.id(), rows, rows.stream().anyMatch(row -> row.cidr().contains(":")));
                }
                case "Ubiquiti" -> readAirOs(host.id(), link);
                case "MikroTik" -> readRouterOs(host.id(), link);
                default -> throw new IllegalArgumentException("Fabricante sem suporte.");
            };
        }
    }

    private Result readVsolution(Host host, Connection credentials) throws IOException {
        var inventory = EquipmentAddressReaders.vsolution(
            vsolution.runningConfiguration(host.ip(), credentials, () -> {}, 120));
        var rows = normalize(host.id(), inventory.addresses());
        boolean ipv6 = inventory.addresses().stream().anyMatch(row -> row.cidr().contains(":"));
        return new Result(rows, ipv6, false, true, null, Set.of(), inventory.physicalPorts());
    }

    private Result readSwos(Host host, Connection credentials) throws IOException {
        var management = swos.management(host.ip(), credentials);
        // SwOS exposes a management address without a subnet mask.
        var address = new EquipmentAddressReaders.Address("Gerência", management.address() + "/32", management.vid());
        return new Result(normalize(host.id(), List.of(address)), false, false, true, null, Set.of(),
            swos.interfaces(host.ip(), credentials));
    }

    private Result readMimosa(Host host, Connection credentials) throws Exception {
        JsonNode dashboard = null;
        try {
            dashboard = json.readTree(mimosa.dashboard(host.ip(), credentials.port(), credentials.password(), false));
        } catch (IllegalArgumentException | JsonProcessingException unavailable) {
            LOG.debug("Formato do dashboard Mimosa não reconhecido no escaneamento do host {}", host.id());
        }
        String managementPage = null;
        try {
            managementPage = mimosa.managementPage(host.ip(), credentials.port(), credentials.password());
        } catch (InterruptedException | MimosaHttps.AuthenticationRejected ex) {
            throw ex;
        } catch (IllegalArgumentException | IOException unavailable) {
            LOG.debug("Página de gerência Mimosa indisponível no escaneamento do host {}", host.id());
        }
        var reading = MimosaManagement.read(dashboard, managementPage);
        if (reading.address() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                "O TraceOne não conseguiu identificar o IP e a máscara de gerência nas respostas HTTPS da Mimosa. Confira Preferences → Management no equipamento.");
        }
        if (!reading.vlanRead()) {
            try {
                byte[] configuration = mimosa.backup(host.ip(), credentials.port(), credentials.password(), () -> {}, 10);
                if (configuration != null) {
                    reading = MimosaManagement.readConfigurationVlan(reading, new String(configuration, StandardCharsets.UTF_8));
                }
            } catch (InterruptedException ex) {
                throw ex;
            } catch (IllegalArgumentException | IOException unavailable) {
                LOG.debug("Configuração Mimosa indisponível para identificar a VLAN de gerência do host {}", host.id());
            }
        }
        var address = reading.address();
        return new Result(normalize(host.id(), List.of(address)), address.cidr().contains(":"), false, reading.vlanRead());
    }

    private static Result readRouterOs(String hostId, UbiquitiSsh.Link link) throws Exception {
        var vlans = parseVlans(link.routerOsVlans());
        var rows = new ArrayList<>(parse(hostId, link.routerOsAddresses(false), vlans));
        boolean ipv6 = appendIpv6(hostId, rows, () -> parse(hostId, link.routerOsAddresses(true), vlans));
        return new Result(List.copyOf(rows), ipv6, false);
    }

    private static Result readCisco(String hostId, UbiquitiSsh.Link link) throws Exception {
        try (var cli = link.ciscoCli()) {
            var vlans = EquipmentAddressReaders.ciscoVlans(cli.command(CiscoCli.IPAM_VLANS));
            var rows = new ArrayList<>(normalize(hostId, EquipmentAddressReaders.cisco(cli.command(CiscoCli.IPAM_IPV4), vlans, false)));
            boolean ipv6 = appendIpv6(hostId, rows,
                () -> normalize(hostId, EquipmentAddressReaders.cisco(cli.command(CiscoCli.IPAM_IPV6), vlans, true)));
            return new Result(List.copyOf(rows), ipv6, false);
        }
    }

    private static Result readDatacom(String hostId, UbiquitiSsh.Link link) throws Exception {
        try (var cli = link.datacomCli()) {
            String ipv4;
            try {
                ipv4 = cli.command("show ip interface vrf all brief");
            } catch (DatacomCli.CommandRejectedException ex) {
                ipv4 = cli.command("show ip interface brief");
            }
            var rows = new ArrayList<>(normalize(hostId, EquipmentAddressReaders.datacom(ipv4, false)));
            boolean ipv6 = appendIpv6(hostId, rows, () -> normalize(hostId,
                EquipmentAddressReaders.datacom(cli.command("show ipv6 interface brief"), true)));
            return new Result(List.copyOf(rows), ipv6, false);
        }
    }

    private static Result readAirOs(String hostId, UbiquitiSsh.Link link) throws Exception {
        String vlanTable = link.airOsVlans();
        String bridges = vlanTable.isBlank() ? "" : link.command("brctl show");
        var vlans = EquipmentAddressReaders.airOsVlans(vlanTable, bridges);
        String output;
        boolean ifconfig = false;
        try {
            output = link.command("ip addr show");
        } catch (IOException ex) {
            output = link.command("ifconfig -a");
            ifconfig = true;
        }
        return result(hostId, EquipmentAddressReaders.airOs(output, vlans, ifconfig), true);
    }

    private static Result result(String hostId, List<EquipmentAddressReaders.Address> addresses, boolean ipv6) {
        return new Result(normalize(hostId, addresses), ipv6, false);
    }

    @FunctionalInterface
    private interface AddressQuery {
        List<IpamAddressRepository.Discovered> read() throws Exception;
    }

    private static boolean appendIpv6(String hostId, List<IpamAddressRepository.Discovered> rows,
                                      AddressQuery query) throws InterruptedException {
        try {
            rows.addAll(query.read());
            return true;
        } catch (InterruptedException ex) {
            throw ex;
        } catch (Exception ex) {
            LOG.warn("IPv6 indisponível na descoberta do host {}. A prévia contém apenas IPv4.", hostId);
            return false;
        }
    }

    private static List<String> replyRows(String output) {
        var lines = output.strip().lines().toList();
        if (lines.size() < 2 || !"IPAM-BEGIN".equals(lines.getFirst()) || !"IPAM-END".equals(lines.getLast())) {
            throw new IllegalArgumentException("Resposta incompleta do RouterOS.");
        }
        return lines.subList(1, lines.size() - 1);
    }

    private static Map<String, Integer> parseVlans(String output) {
        var vlans = new HashMap<String, Integer>();
        for (String line : replyRows(output)) {
            String[] fields = line.split("\\t", -1);
            if (fields.length != 2 || fields[0].isBlank() || !fields[1].matches("[0-9]{1,4}")) {
                throw new IllegalArgumentException("VLAN inválida na resposta do RouterOS.");
            }
            int vid = Integer.parseInt(fields[1]);
            if (vid < 1 || vid > 4094 || vlans.putIfAbsent(fields[0], vid) != null) {
                throw new IllegalArgumentException("VLAN inválida na resposta do RouterOS.");
            }
        }
        return vlans;
    }

    static List<IpamAddressRepository.Discovered> parse(String hostId, String output, Map<String, Integer> vlans) {
        var addresses = new ArrayList<EquipmentAddressReaders.Address>();
        for (String line : replyRows(output)) {
            String[] fields = line.split("\\t", -1);
            if (fields.length != 2) throw new IllegalArgumentException("Resposta inválida do RouterOS.");
            addresses.add(new EquipmentAddressReaders.Address(fields[1], fields[0], vlans.get(fields[1])));
        }
        return normalize(hostId, addresses);
    }

    private static List<IpamAddressRepository.Discovered> normalize(String hostId, List<EquipmentAddressReaders.Address> addresses) {
        var rows = new LinkedHashSet<IpamAddressRepository.Discovered>();
        for (var row : addresses) {
            if (row.name().isBlank() || row.name().length() > 255 || row.name().codePoints().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("Nome de interface inválido.");
            }
            String[] cidr = row.cidr().split("/", -1);
            if (cidr.length != 2 || !cidr[1].matches("[0-9]{1,3}")) {
                throw new IllegalArgumentException("Endereço sem prefixo válido.");
            }
            var address = IpPrefix.addressOf(cidr[0]);
            int length = Integer.parseInt(cidr[1]);
            if (length > address.bits()) throw new IllegalArgumentException("Prefixo inválido.");
            if (IPV4_LINK_LOCAL.contains(address) || IPV6_LINK_LOCAL.contains(address)) continue;
            rows.add(new IpamAddressRepository.Discovered(hostId, row.name(), address.addressText(address.network()), length, row.vid(), null, null));
        }
        return List.copyOf(rows);
    }
}
