package br.com.scriptping.ipam;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class EquipmentAddressReaders {
    record Address(String name, String cidr, Integer vid) {}

    private static final String IPV4 = "[0-9.]+";
    private static final String CIDR = "[0-9a-fA-F:.]+/[0-9]{1,3}";
    private static final Pattern CISCO_INTERFACE = Pattern.compile("^(\\S+) is .+, line protocol is .+$");
    private static final Pattern CISCO_IPV4 = Pattern.compile("(?i)^(?:Internet address is|Secondary address(?: is)?) (" + CIDR + ").*$");
    private static final Pattern CISCO_IPV6 = Pattern.compile("(?i)^([0-9a-f:.]+), subnet is [0-9a-f:.]+(/\\d{1,3})(?:\\s.*)?$");
    private static final Pattern CISCO_VLAN = Pattern.compile("(?i)^Encapsulation 802\\.1Q.*\\bVlan ID\\s+(\\d{1,4})\\b");
    private static final Pattern CISCO_SVI = Pattern.compile("(?i)^Vlan(\\d{1,4})$");
    private static final Pattern DMOS_HEADER = Pattern.compile("(?i)Interface[- ]name\\s+Logical[- ]interface\\s+Address");
    private static final Pattern DMOS_ADDRESS = Pattern.compile("(?:^|\\s)(" + CIDR + ")(?:\\s|$)");
    private static final Pattern DMOS_VLAN = Pattern.compile("(?i)^(.+?)\\s+l3-vlan[ -](\\d{1,4})$");
    private static final Pattern DIGISTAR_ROW = Pattern.compile("(?im)^\\s*(" + CIDR + ")\\h+(?:(\\d{1,4}|-)\\h+)?"
        + "(?:[0-9a-f]{2}:){5}[0-9a-f]{2}\\s+(in-band|out-of-band)\\s*$");
    private static final Pattern DIGISTAR_HEADER = Pattern.compile("(?i)Address\\s+VLAN\\s+MAC\\s+Type");
    private static final Pattern AIROS_INTERFACE = Pattern.compile("^\\d+: ([^:@]+)(?:@[^:]+)?:\\s");
    private static final Pattern AIROS_ADDRESS = Pattern.compile("^inet(6)?\\s+(" + CIDR + ")\\b");
    private static final Pattern IFCONFIG_INTERFACE = Pattern.compile("^(\\S+?)(?::)?\\s+(?:Link encap:|flags=)");
    private static final Pattern IFCONFIG_IPV4 = Pattern.compile("^inet\\s+(?:addr:\\s*)?(" + IPV4 + ").*?(?:Mask:|netmask\\s+)(" + IPV4 + ")");
    private static final Pattern IFCONFIG_IPV6 = Pattern.compile("^inet6\\s+(?:addr:\\s*)?([0-9a-fA-F:]+)(?:/(\\d{1,3})|\\s+prefixlen\\s+(\\d{1,3}))");
    private static final Pattern AIROS_VLAN = Pattern.compile("^\\s*([^|]+?)\\s*\\|\\s*(\\d{1,4})\\s*\\|");
    private static final Pattern VSOLUTION_PORT = Pattern.compile("(?i)^(?:epon|(?:ten)?gigabitethernet|fastethernet) [0-9]+/[0-9]+$");
    private static final Pattern VSOLUTION_VLAN = Pattern.compile("(?i)^vlan ([0-9]{1,4})$");
    private static final Pattern VSOLUTION_ADDRESS = Pattern.compile(
        "(?i)^(?:ip|ipv6) address\\s+(" + CIDR + "|" + IPV4 + "\\s+" + IPV4 + ")(?:\\s+secondary)?$");
    private EquipmentAddressReaders() {}

    static Map<String, Integer> ciscoVlans(String output) {
        var vlans = new HashMap<String, Integer>();
        String name = null;
        for (String line : output.lines().toList()) {
            var header = CISCO_INTERFACE.matcher(line);
            if (header.matches()) {
                name = header.group(1);
                var svi = CISCO_SVI.matcher(name);
                if (svi.matches()) vlans.put(name, vid(svi.group(1)));
            }
            var vlan = CISCO_VLAN.matcher(line.strip());
            if (name != null && vlan.find()) vlans.put(name, vid(vlan.group(1)));
        }
        if (name == null) throw unknown("Cisco");
        return vlans;
    }

    static List<Address> cisco(String output, Map<String, Integer> vlans, boolean ipv6) {
        var rows = new ArrayList<Address>();
        String name = null;
        for (String line : output.lines().toList()) {
            var header = CISCO_INTERFACE.matcher(line);
            if (header.matches()) name = header.group(1);
            var address = (ipv6 ? CISCO_IPV6 : CISCO_IPV4).matcher(line.strip());
            if (name != null && address.matches()) {
                String cidr = address.group(1) + (ipv6 ? address.group(2) : "");
                rows.add(new Address(name, cidr, vlans.get(name)));
            }
        }
        if (name == null) throw unknown("Cisco");
        return rows;
    }

    static List<Address> datacom(String output, boolean ipv6) {
        var rows = new ArrayList<Address>();
        String name = null;
        Integer vlan = null;
        if (!DMOS_HEADER.matcher(output).find()) throw unknown("Datacom");
        for (String line : output.lines().toList()) {
            var address = DMOS_ADDRESS.matcher(line);
            if (!address.find() || address.group(1).contains(":") != ipv6) continue;
            String columns = line.substring(0, address.start()).strip();
            if (!columns.isEmpty()) {
                if (!ipv6) columns = columns.split("\\s+", 2)[1];
                var tagged = DMOS_VLAN.matcher(columns);
                if (tagged.matches()) {
                    name = tagged.group(1).strip();
                    vlan = vid(tagged.group(2));
                } else {
                    // The management and loopback display names span two words.
                    String[] fields = columns.split("\\s+");
                    int words = Set.of("mgmt", "loopback").contains(fields[0]) ? 2 : 1;
                    if (fields.length <= words) throw unknown("Datacom");
                    name = String.join(" ", java.util.Arrays.copyOf(fields, words));
                    vlan = null;
                }
            }
            if (name == null) throw unknown("Datacom");
            rows.add(new Address(name, address.group(1), vlan));
        }
        return rows;
    }

    static List<Address> digistar(String output) {
        if (!DIGISTAR_HEADER.matcher(output).find()) throw unknown("Digistar");
        var rows = new ArrayList<Address>();
        var row = DIGISTAR_ROW.matcher(output);
        while (row.find()) {
            boolean inBand = row.group(3).equalsIgnoreCase("in-band");
            Integer vlan = inBand ? vid(row.group(2)) : null;
            if (inBand && vlan == null) throw unknown("Digistar");
            rows.add(new Address(inBand ? "in-band VLAN " + vlan : "out-of-band", row.group(1), vlan));
        }
        if (output.lines().filter(line -> DMOS_ADDRESS.matcher(line).find()).count() != rows.size()) throw unknown("Digistar");
        return rows;
    }

    record VsolutionInterfaces(List<Address> addresses, List<String> physicalPorts) {}

    static VsolutionInterfaces vsolution(String configuration) {
        var addresses = new ArrayList<Address>();
        var ports = new LinkedHashSet<String>();
        String name = null;
        Integer vlan = null;
        for (String raw : configuration.lines().toList()) {
            String line = raw.strip();
            if (line.startsWith("interface ")) {
                name = line.substring("interface ".length()).strip();
                var svi = VSOLUTION_VLAN.matcher(name);
                vlan = svi.matches() ? vid(svi.group(1)) : null;
                if (VSOLUTION_PORT.matcher(name).matches()) ports.add(name);
            } else if (line.equals("exit") || line.equals("end") || line.startsWith("!")) {
                name = null;
                vlan = null;
            } else if (name != null) {
                var address = VSOLUTION_ADDRESS.matcher(line);
                if (address.matches()) {
                    String[] fields = address.group(1).split("\\s+");
                    String cidr = fields.length == 1 ? fields[0] : withMask(fields[0], fields[1]);
                    addresses.add(new Address(name, cidr, vlan));
                }
            }
        }
        if (ports.isEmpty() && addresses.isEmpty()) throw unknown("V-Solution");
        return new VsolutionInterfaces(List.copyOf(addresses), List.copyOf(ports));
    }

    static Map<String, Integer> airOsVlans(String vlanOutput, String bridgeOutput) {
        var vlans = new HashMap<String, Integer>();
        for (String line : vlanOutput.lines().toList()) {
            var vlan = AIROS_VLAN.matcher(line);
            if (vlan.find()) vlans.put(vlan.group(1), vid(vlan.group(2)));
        }
        var bridges = new HashMap<String, Set<String>>();
        Set<String> members = null;
        for (String line : bridgeOutput.lines().skip(1).toList()) {
            if (line.isBlank()) continue;
            var fields = line.strip().split("\\s+");
            if (!Character.isWhitespace(line.charAt(0)) && fields.length >= 3) {
                members = bridges.computeIfAbsent(fields[0], key -> new HashSet<>());
                if (fields.length == 4) members.add(fields[3]);
            } else if (members != null && fields.length == 1) {
                members.add(fields[0]);
            }
        }
        bridges.forEach((bridge, ports) -> {
            var vids = new HashSet<Integer>();
            ports.forEach(port -> vids.add(vlans.get(port)));
            if (vids.size() == 1 && !vids.contains(null)) vlans.putIfAbsent(bridge, vids.iterator().next());
        });
        return vlans;
    }

    static List<Address> airOs(String output, Map<String, Integer> vlans, boolean ifconfig) {
        var rows = new ArrayList<Address>();
        String name = null;
        for (String line : output.lines().toList()) {
            var header = (ifconfig ? IFCONFIG_INTERFACE : AIROS_INTERFACE).matcher(line);
            if (header.find()) name = header.group(1);
            if (name == null || "lo".equals(name)) continue;
            String value = line.strip();
            if (!ifconfig) {
                var address = AIROS_ADDRESS.matcher(value);
                if (address.find()) rows.add(new Address(name, address.group(2), vlans.get(name)));
            } else {
                var ipv4 = IFCONFIG_IPV4.matcher(value);
                var ipv6 = IFCONFIG_IPV6.matcher(value);
                if (ipv4.find()) rows.add(new Address(name, withMask(ipv4.group(1), ipv4.group(2)), vlans.get(name)));
                if (ipv6.find()) {
                    String length = ipv6.group(2) != null ? ipv6.group(2) : ipv6.group(3);
                    rows.add(new Address(name, ipv6.group(1) + "/" + length, vlans.get(name)));
                }
            }
        }
        if (name == null) throw unknown("Ubiquiti");
        return rows;
    }

    static String withMask(String ip, String mask) {
        var bits = IpPrefix.addressOf(mask);
        int length = bits.network().bitCount();
        if (bits.bits() != 32 || !bits.network().equals(java.math.BigInteger.ONE.shiftLeft(length)
            .subtract(java.math.BigInteger.ONE).shiftLeft(32 - length))) {
            throw new IllegalArgumentException("Máscara IPv4 inválida.");
        }
        return ip + "/" + length;
    }

    private static Integer vid(String value) {
        if (value == null || !value.matches("[0-9]{1,4}")) return null;
        int id = Integer.parseInt(value);
        return id >= 1 && id <= 4094 ? id : null;
    }

    private static IllegalArgumentException unknown(String manufacturer) {
        return new IllegalArgumentException("Formato de endereços ou VLANs não reconhecido para " + manufacturer + ".");
    }
}
