package br.com.scriptping.reports;

import br.com.scriptping.availability.AvailabilitySettings;

import br.com.scriptping.hosts.HostRepository;
import br.com.scriptping.hosts.ManagedHost;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import static br.com.scriptping.reports.ReportPdf.Alignment.*;

@Service
class OutageReport {
    private static final int MINIMUM_LOSSES = 30;
    private static final long MINUTE = 60_000;
    private final JdbcTemplate jdbc;
    private final HostRepository hosts;
    private final ZoneId zone;
    @org.springframework.beans.factory.annotation.Autowired
    private AvailabilitySettings settings;
    private final long cadence;

    OutageReport(JdbcTemplate jdbc, HostRepository hosts,
                 @Value("${spring.jackson.time-zone:America/Sao_Paulo}") String zone,
                 @Value("#{availabilitySettings.number('interval')}") long cadence) {
        this.jdbc = jdbc;
        this.hosts = hosts;
        this.zone = ZoneId.of(zone);
        this.cadence = cadence;
    }

    enum Sort { NAME, ONLINE, OFFLINE, AFFECTED, FULL_LOSS }

    record Row(String name, long onlineMs, long offlineMs, long affectedMinutes, long fullLossMinutes) {
        List<String> cells() {
            return List.of(name, duration(onlineMs), duration(offlineMs),
                ReportPdf.number(affectedMinutes), ReportPdf.number(fullLossMinutes));
        }
    }

    record Result(String period, String coverage, List<Row> rows) {}

    private record Point(String hostId, long online, long offline, long affected, long fullLoss) {}

    private static final class GroupTotals {
        private final String name;
        private long hosts;
        private long online;
        private long offline;
        private long affected;
        private long fullLoss;

        GroupTotals(String name) {
            this.name = name;
        }

        void add(Point point) {
            hosts++;
            online += point.online();
            offline += point.offline();
            affected += point.affected();
            fullLoss += point.fullLoss();
        }

        Row averageTimes() {
            return new Row(name, online / hosts, offline / hosts, affected, fullLoss);
        }
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Result generate(LocalDateTime start, LocalDateTime end, Sort sort, boolean descending) {
        Instant from = start.atZone(zone).toInstant();
        Instant to = end.atZone(zone).toInstant();
        long since = from.toEpochMilli();
        long until = to.toEpochMilli();
        if (since >= until || since % MINUTE != 0 || until % MINUTE != 0 || to.isAfter(Instant.now())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Informe um período passado válido, com precisão de minuto.");
        }

        long complete = jdbc.queryForObject(
            "SELECT complete_through FROM ping_aggregation_progress WHERE id=1", Long.class);
        long through = Math.min(until, complete);
        long retainedSince=Math.max(since,jdbc.queryForObject(
            "SELECT COALESCE(MAX(retained_from),0) FROM ping_history_retention WHERE resolution=60000",Long.class));
        // Combine targets per host and minute so an IP change cannot count a host twice.
        String cadenceSql=Long.toString(cadence);
        if (settings!=null) {
            var history=settings.state().history();
            var sql=new StringBuilder("CASE ");
            for (var v:history.descendingMap().values())
                sql.append("WHEN minute_at >= ").append(v.start()).append(" THEN ").append(v.config().number("interval")).append(" ");
            cadenceSql=sql.append("END").toString();
        }
        var points = jdbc.query("""
            WITH host_minutes AS (
                SELECT host_id, bucket_at AS minute_at, SUM(healthy + degraded) AS replies, SUM(lost) AS losses
                FROM ping_aggregate_history WHERE resolution=60000 AND bucket_at >= ? AND bucket_at < ? AND healthy + degraded + lost > 0
                GROUP BY host_id, bucket_at
            )
            SELECT host_id,
                SUM(LEAST(60000, replies * (%s))),
                SUM(CASE WHEN losses >= ? THEN
                    LEAST(GREATEST(0, 60000 - replies * (%s)), losses * (%s)) ELSE 0 END),
                SUM(CASE WHEN losses >= ? THEN 1 ELSE 0 END),
                SUM(CASE WHEN losses >= ? AND replies = 0 THEN 1 ELSE 0 END)
            FROM host_minutes
            GROUP BY host_id
            """.formatted(cadenceSql,cadenceSql,cadenceSql), (rs, n) -> new Point(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4),
                rs.getLong(5)), retainedSince, through, MINIMUM_LOSSES,
                MINIMUM_LOSSES, MINIMUM_LOSSES);

        var inventory = (points.isEmpty() ? List.<ManagedHost>of() : hosts.all()).stream()
            .collect(Collectors.toMap(ManagedHost::id, Function.identity()));
        var groups = new HashMap<String, GroupTotals>();
        for (var point : points) {
            var host = inventory.get(point.hostId());
            if (host == null) continue;
            for (var group : host.groups()) {
                groups.computeIfAbsent(group.id(), id -> new GroupTotals(group.name())).add(point);
            }
        }

        var byName = Comparator.comparing(Row::name, String.CASE_INSENSITIVE_ORDER);
        Comparator<Row> order = switch (sort) {
            case NAME -> byName;
            case ONLINE -> Comparator.comparingLong(Row::onlineMs);
            case OFFLINE -> Comparator.comparingLong(Row::offlineMs);
            case AFFECTED -> Comparator.comparingLong(Row::affectedMinutes);
            case FULL_LOSS -> Comparator.comparingLong(Row::fullLossMinutes);
        };
        var rows = groups.entrySet().stream().filter(group -> group.getValue().affected > 0)
            .sorted(java.util.Map.Entry.comparingByKey()).map(group -> group.getValue().averageTimes())
            .sorted((descending ? order.reversed() : order).thenComparing(byName)).toList();
        String coverage = jdbc.query("""
            SELECT MIN(bucket_at), MAX(bucket_at) FROM ping_aggregate_history WHERE resolution=60000 AND bucket_at >= ? AND bucket_at < ?
            """, rs -> {
                rs.next();
                Long first = rs.getObject(1, Long.class);
                if (first == null) return "Nenhum minuto consolidado disponível neste período. O relatório exige histórico com resolução de um minuto.";
                long last = rs.getLong(2) + MINUTE;
                if (first > since || last < until) {
                    return "Histórico consolidado parcial entre " + date(first) + " e " + date(last) + ".";
                }
                return "";
            }, retainedSince, through);
        return new Result(date(since) + " a " + date(until), coverage, rows);
    }

    private String date(long millis) {
        return ReportPdf.date(Instant.ofEpochMilli(millis), zone);
    }

    private static String duration(long millis) {
        long seconds = millis / 1000;
        return "%02d:%02d:%02d".formatted(seconds / 3600, seconds / 60 % 60, seconds % 60);
    }

    static ReportPdf.Document pdf(Result result, ReportPdf.Issuance issuance) {
        var report = ReportCatalog.OUTAGES;
        return ReportPdf.render(new ReportPdf.Definition(report.id(), report.name(), result.period(),
            ReportPdf.Orientation.LANDSCAPE, List.of(),
            result.coverage(),
            List.of(new ReportPdf.Column("Grupo de hosts", 50, LEFT),
                new ReportPdf.Column("Online médio", 12, RIGHT), new ReportPdf.Column("Offline médio", 12, RIGHT),
                new ReportPdf.Column("Min. afetados", 12, RIGHT), new ReportPdf.Column("Min. 100%", 14, RIGHT)),
            result.rows().stream().map(Row::cells).toList(),
            "Nenhum grupo com pelo menos 30 perdas em um minuto no histórico consultado.",
            "Total de grupos: " + ReportPdf.number(result.rows().size())), issuance);
    }
}
