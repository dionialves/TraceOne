package br.com.scriptping.fiber;

import br.com.scriptping.zabbix.ZabbixClient;
import com.fasterxml.jackson.databind.JsonNode;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

@Service
public class OltMonitoring {
    private static final Pattern ACCENTS = Pattern.compile("\\p{M}+");
    private static final Pattern INTERFACE_KEY = Pattern.compile("^net\\.if\\.(in|out)\\[([^,\\]]+)");
    private static final Pattern INTERFACE_NAME = Pattern.compile("(?i)^Interface\\s+(.+?)\\s*:\\s*(.+)$");
    private final ZabbixClient zabbix;

    public OltMonitoring(ZabbixClient zabbix) {
        this.zabbix = zabbix;
    }

    public record Point(long clock, double value) {}
    public record Series(String name, String units, String latest, long clock, List<Point> points) {}
    public record Interface(String id, String name) {}
    public record Dashboard(Map<String, List<Series>> metrics, List<Interface> interfaces, String selectedInterface,
                            boolean historyUnavailable) {}

    private record Item(String id, String name, String units, String latest, long clock, int type) {}
    private record Traffic(String name, Map<String, Item> directions) {
        double latestBitsPerSecond() {
            return directions.values().stream().mapToDouble(OltMonitoring::latestBitsPerSecond).sum();
        }
    }

    public Dashboard read(String hostId, String requestedInterface) {
        return read(hostId, requestedInterface, true);
    }

    public Dashboard readTraffic(String hostId, String requestedInterface) {
        return read(hostId, requestedInterface, false);
    }

    private Dashboard read(String hostId, String requestedInterface, boolean includeEquipmentMetrics) {
        if (!zabbix.configured()) throw new IllegalStateException("Integração Zabbix indisponível.");
        var metrics = new LinkedHashMap<String, List<Item>>();
        var traffic = new LinkedHashMap<String, Traffic>();
        for (var row : zabbix.oltItems(hostId)) {
            var item = new Item(row.path("itemid").asText(), row.path("name").asText(),
                row.path("units").asText(), row.path("lastvalue").asText(), row.path("lastclock").asLong(),
                row.path("value_type").asInt(-1));
            String key = row.path("key_").asText();
            var binding = trafficBinding(key, item);
            if (binding != null) {
                var port = traffic.computeIfAbsent(binding.id(), ignored -> new Traffic(binding.name(), new LinkedHashMap<>()));
                String direction = binding.incoming() ? "Download (RX)" : "Upload (TX)";
                var previous = port.directions().get(direction);
                if (previous == null || item.clock() > previous.clock()) port.directions().put(direction, item);
                continue;
            }
            if (!includeEquipmentMetrics || requestedInterface != null) continue;
            String category = category(key, item.name(), item.units(), row.path("snmp_oid").asText());
            if (category != null) metrics.computeIfAbsent(category, ignored -> new ArrayList<>()).add(item);
        }
        var interfaces = traffic.entrySet().stream()
            .map(entry -> new Interface(entry.getKey(), entry.getValue().name()))
            .sorted(Comparator.comparing(Interface::name, String.CASE_INSENSITIVE_ORDER).thenComparing(Interface::id))
            .toList();
        String selected = requestedInterface == null
            ? interfaces.stream().map(Interface::id)
                .max(Comparator.comparingDouble(id -> traffic.get(id).latestBitsPerSecond())).orElse(null)
            : requestedInterface;
        var port = traffic.get(selected);
        if (port != null) {
            metrics.put("traffic", port.directions().entrySet().stream().map(entry -> {
                var item = entry.getValue();
                return new Item(item.id(), entry.getKey(), item.units(), item.latest(), item.clock(), item.type());
            }).toList());
        }
        var history = new HashMap<String, List<Point>>();
        boolean historyUnavailable = false;
        long since = Instant.now().minus(Duration.ofHours(24)).getEpochSecond();
        for (int type : new int[] {0, 3}) {
            var ids = metrics.getOrDefault("traffic", List.of()).stream()
                .filter(item -> item.type() == type)
                .map(Item::id).distinct().toList();
            if (ids.isEmpty()) continue;
            try {
                for (var row : zabbix.numericHistory(type, ids, since)) {
                    addPoint(history, row);
                }
            } catch (RuntimeException ex) {
                historyUnavailable = true;
            }
        }
        var result = new LinkedHashMap<String, List<Series>>();
        metrics.forEach((category, items) -> result.put(category, items.stream()
            .map(item -> series(item, history.getOrDefault(item.id(), List.of()))).toList()));
        return new Dashboard(result, interfaces, selected, historyUnavailable);
    }

    private record TrafficBinding(String id, String name, boolean incoming) {}

    private static double latestBitsPerSecond(Item item) {
        if (item.clock() <= 0) return 0;
        try {
            double value = Double.parseDouble(item.latest()) * (item.units().equals("Bps") ? 8 : 1);
            return Double.isFinite(value) && value > 0 ? value : 0;
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static TrafficBinding trafficBinding(String key, Item item) {
        if (!Set.of("bps", "Bps").contains(item.units()) || (item.type() != 0 && item.type() != 3)) return null;
        var name = INTERFACE_NAME.matcher(item.name().strip());
        boolean named = name.matches();
        if (named) {
            String label = name.group(1).strip();
            String metric = normalize(name.group(2));
            if (metric.equals("trafego entrada") || metric.equals("trafego saida")) {
                return new TrafficBinding(label.toLowerCase(Locale.ROOT), label, metric.equals("trafego entrada"));
            }
        }

        var standard = INTERFACE_KEY.matcher(key);
        if (!standard.find()) return null;
        String id = standard.group(2).replace("\"", "")
            .replaceFirst("^(?:ifHCInOctets|ifHCOutOctets|ifInOctets|ifOutOctets)[.]", "");
        return new TrafficBinding(id, named ? name.group(1).strip() : item.name(), standard.group(1).equals("in"));
    }

    private static String normalize(String value) {
        return ACCENTS.matcher(Normalizer.normalize(value, Normalizer.Form.NFD))
            .replaceAll("").strip().toLowerCase(Locale.ROOT);
    }

    private static void addPoint(Map<String, List<Point>> history, JsonNode row) {
        try {
            double value = Double.parseDouble(row.path("value").asText());
            long clock = row.path("clock").asLong();
            if (Double.isFinite(value) && clock > 0) {
                history.computeIfAbsent(row.path("itemid").asText(), key -> new ArrayList<>()).add(new Point(clock, value));
            }
        } catch (NumberFormatException ignored) {
            // An invalid sample must not be drawn as zero.
        }
    }

    private static Series series(Item item, List<Point> points) {
        return new Series(item.name(), item.units(), item.clock() > 0 ? item.latest() : null, item.clock(),
            points.stream().sorted(Comparator.comparingLong(Point::clock)).toList());
    }

    static String category(String key, String name, String units, String oid) {
        String normalized = normalize(name);
        key = key.toLowerCase(Locale.ROOT);
        oid = oid.replaceFirst("^\\.", "");
        if (key.equals("system.name") || key.contains("sysname") || oid.equals("1.3.6.1.2.1.1.5.0") || normalized.equals("system name")) return "name";
        if (key.equals("system.descr") || key.contains("sysdescr") || oid.equals("1.3.6.1.2.1.1.1.0") || normalized.equals("system description")) return "description";
        if (key.startsWith("system.uptime") || key.equals("system.net.uptime") || key.contains("sysuptime") || oid.equals("1.3.6.1.2.1.1.3.0") || normalized.contains("uptime")) return "uptime";
        if (key.equals("system.cpu.util") || key.startsWith("system.cpu.util[") || key.startsWith("cpu.util")
                || (units.equals("%") && (normalized.contains("cpu") || normalized.contains("processor")))) return "cpu";
        if (!units.equals("%")) {
            boolean memory = normalized.contains("memory") || normalized.contains("memoria");
            if (key.equals("vm.memory.total") || key.equals("vm.memory.size[total]")
                    || memory && (normalized.contains("total"))) return "memoryTotal";
            if (key.equals("vm.memory.used") || key.equals("vm.memory.size[used]")
                    || memory && (normalized.contains("used") || normalized.contains("utilizada")
                        || normalized.contains("usada") || normalized.contains("usage"))) return "memoryUsed";
        }
        if (key.contains("temperature") || normalized.contains("temperatur")) return "temperature";
        return null;
    }
}
