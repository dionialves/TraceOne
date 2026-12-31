package br.com.scriptping.availability;

import br.com.scriptping.zabbix.Host;
import java.text.Normalizer;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.web.bind.annotation.*;
import org.springframework.http.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class AvailabilityDashboardController {
    private final AvailabilityDashboard dashboard;
    @org.springframework.beans.factory.annotation.Autowired
    private AvailabilitySettings settings;
    @org.springframework.beans.factory.annotation.Autowired
    private IndicatorProjection projection;
    private int number(String key) {
        return (settings==null ? AvailabilitySettings.seed() : settings.current()).number(key);
    }
    public AvailabilityDashboardController(AvailabilityDashboard dashboard) { this.dashboard = dashboard; }
    public record Response(List<Host.Group> groups, AvailabilityDashboard.View view) {}
    @GetMapping("/api/availability")
    public ResponseEntity<Response> data(@RequestParam(defaultValue = "#{availabilitySettings.number('period')}") int minutes,
        @RequestParam(defaultValue = "") String groupId) {
        if (!AvailabilityDashboard.MINUTES.contains(minutes))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Período inválido");
        var result = dashboard.query(minutes, groupId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(new Response(result.groups(), result.view()));
    }

    public record Page(int number, int pages, int total, int selectedTotal, int size) {}
    public record DashboardResponse(List<Host.Group> groups, AvailabilityDashboard.View view,
        Page page, String collectionStatus, String hostName) {}

    public ResponseEntity<DashboardResponse> dashboard(int minutes, String groupId, String q,
        String sort, String direction, int page) {
        return dashboard(minutes, groupId, q, sort, direction, page, null, null, null);
    }

    public ResponseEntity<DashboardResponse> dashboard(int minutes, String groupId, String q,
        String sort, String direction, int page, Long from, Long to, Integer bucket) {
        return dashboard(minutes, groupId, q, sort, direction, page, from, to, bucket, false, "");
    }

    public ResponseEntity<DashboardResponse> dashboard(int minutes, String groupId, String q,
        String sort, String direction, int page, Long from, Long to, Integer bucket,
        boolean groupTable, String tableGroups) {
        return dashboard(minutes, groupId, q, sort, direction, page, from, to, bucket, groupTable, tableGroups, "", "");
    }

    public ResponseEntity<DashboardResponse> dashboard(int minutes, String groupId, String q,
        String sort, String direction, int page, Long from, Long to, Integer bucket,
        boolean groupTable, String tableGroups, String hostId, String knownVersion) {
        return dashboard(minutes, groupId, q, sort, direction, page, from, to, bucket, groupTable, tableGroups,
            hostId, knownVersion, false);
    }

    @GetMapping("/api/availability/dashboard")
    public ResponseEntity<DashboardResponse> dashboard(
        @RequestParam(defaultValue = "#{availabilitySettings.number('period')}") int minutes,
        @RequestParam(defaultValue = "") String groupId,
        @RequestParam(defaultValue = "") String q,
        @RequestParam(defaultValue = "name") String sort,
        @RequestParam(defaultValue = "asc") String direction,
        @RequestParam(defaultValue = "1") int page,
        @RequestParam(required = false) Long from,
        @RequestParam(required = false) Long to,
        @RequestParam(required = false) Integer bucket,
        @RequestParam(defaultValue = "false") boolean groupTable,
        @RequestParam(defaultValue = "") String tableGroups,
        @RequestParam(defaultValue = "") String hostId,
        @RequestParam(defaultValue = "") String knownVersion,
        @RequestParam(defaultValue = "false") boolean allRows) {
        if (!AvailabilityDashboard.MINUTES.contains(minutes) || (from == null) != (to == null)
            || (from != null && (from < 0 || to <= from || from % 60_000 != 0 || to % 60_000 != 0
                || to > System.currentTimeMillis() || to - from > number("days") * 86_400_000L))
            || (bucket != null && !Set.of(0, 1, 2, 5, 10, 15, 30, 60, 180, 360, 720, 1440, 2880).contains(bucket))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Período ou agrupamento inválido");
        }
        if (from==null && bucket==null && !knownVersion.isBlank()
            && knownVersion.equals(projection.state(false).version())) {
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        }
        if (!hostId.isBlank()) {
            var host = dashboard.hostView(minutes, hostId.strip(), from, to, bucket);
            var response = host == null ? new DashboardResponse(List.of(), null, null, "CARREGANDO", null)
                : new DashboardResponse(List.of(), new AvailabilityDashboard.View(host.view().report(), List.of()),
                    null, collectionStatus(host.view()), host.name());
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
        }
        boolean historical = from != null || bucket != null;
        AvailabilityDashboard.Result result;
        if (groupTable) {
            result = historical ? dashboard.historical(minutes, groupId, from, to, bucket, true)
                : dashboard.query(minutes, groupId, true);
        } else {
            result = historical ? dashboard.historical(minutes, groupId, from, to, bucket)
                : dashboard.query(minutes, groupId);
        }
        int size=number("pageSize");
        var view = result.view();
        if (view == null) return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(new DashboardResponse(result.groups(), null, new Page(1, 1, 0, 0, size), "CARREGANDO", null));
        String query = normalize(q.strip());
        var candidates = groupTable ? result.groupRows() : view.hosts();
        // A fixed historical result can be filtered, sorted and paged in the browser.
        // Bound the payload and preserve the existing paginated contract otherwise.
        if (historical && allRows && candidates.size() <= 10_000) {
            int pages = Math.max(1, (candidates.size() + size - 1) / size);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new DashboardResponse(result.groups(),
                new AvailabilityDashboard.View(view.report(), candidates),
                new Page(Math.max(1, Math.min(page, pages)), pages, candidates.size(), candidates.size(), size),
                collectionStatus(view), null));
        }
        var selected = new HashSet<>(Arrays.asList(tableGroups.split(",")));
        var rows = candidates.stream().filter(r -> groupTable
                ? tableGroups.isEmpty() || selected.contains(r.id())
                : normalize(r.name() + " " + r.ip() + " " + r.id()).contains(query))
            .sorted(comparator(sort, "desc".equals(direction))).toList();
        int pages = Math.max(1, (rows.size() + size - 1) / size), number = Math.max(1, Math.min(page, pages));
        var subset = rows.subList((number - 1) * size, Math.min(number * size, rows.size()));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new DashboardResponse(result.groups(),
            new AvailabilityDashboard.View(view.report(), subset), new Page(number, pages, rows.size(), candidates.size(), size),
            collectionStatus(view), null));
    }
    private static String collectionStatus(AvailabilityDashboard.View view) {
        return view.hosts().isEmpty() ? "SEM_HOSTS"
            : view.hosts().stream().allMatch(r -> r.status().equals("SEM_DADOS") || r.status().equals("SEM_IP")) ? "SEM_DADOS"
            : view.hosts().stream().anyMatch(r -> !r.collectorHealthy() || !r.fresh()) ? "PARCIAL" : "RECEBENDO";
    }
    private static String normalize(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT);
    }
    private static Comparator<AvailabilityDashboard.Row> comparator(String sort, boolean descending) {
        Function<AvailabilityDashboard.Row, String> text = switch (sort) {
            case "groups" -> r -> r.groups().stream().map(Host.Group::name).sorted().collect(Collectors.joining(", "));
            case "status" -> AvailabilityDashboard.Row::status;
            default -> AvailabilityDashboard.Row::name;
        };
        Comparator<AvailabilityDashboard.Row> order;
        if (Set.of("operational", "technical", "loss", "latency").contains(sort)) {
            Comparator<Double> values = descending ? Comparator.reverseOrder() : Comparator.naturalOrder();
            order = Comparator.comparing(r -> switch (sort) {
                case "operational" -> r.metrics().operational(); case "technical" -> r.metrics().technical();
                case "loss" -> r.metrics().loss(); default -> r.metrics().latency();
            }, Comparator.nullsLast(values));
        } else {
            order = Comparator.comparing(r -> normalize(text.apply(r)));
            if (descending) order = order.reversed();
        }
        return order.thenComparing(AvailabilityDashboard.Row::id);
    }
}
