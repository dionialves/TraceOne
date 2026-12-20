package br.com.scriptping.reports;

import br.com.scriptping.hosts.HostRepository;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import static br.com.scriptping.reports.ReportPdf.Alignment.*;

@Service
class OfflineOnuReport {
    private final JdbcTemplate jdbc;
    private final HostRepository hosts;
    private final ZoneId zone;

    OfflineOnuReport(JdbcTemplate jdbc, HostRepository hosts,
                     @Value("${spring.jackson.time-zone:America/Sao_Paulo}") String zone) {
        this.jdbc = jdbc;
        this.hosts = hosts;
        this.zone = ZoneId.of(zone);
    }

    record Row(String login, String olt, String position, Long offlineSince, String offlineSinceLabel,
               Long days, Long lastReadAt, String lastReadLabel) {}

    record Result(List<Row> rows) {}

    Result generate(Instant now) {
        var names = hosts.all().stream().collect(Collectors.toMap(host -> host.id(),
            host -> host.visibleName() == null || host.visibleName().isBlank() ? host.hostname() : host.visibleName()));
        // Use the stable ONU ID, rather than MAC or position, to isolate each device's history.
        // A non-DOWN observation ends the previous offline sequence.
        var rows = jdbc.query("""
            WITH offline AS (
                SELECT * FROM fiber_onu WHERE present = TRUE AND operational_state = 'DOWN'
            ), boundaries AS (
                SELECT o.id, MAX(h.collected_at) AS last_other
                FROM offline o JOIN fiber_onu_history h ON h.onu_id = o.id
                WHERE h.operational_state IS DISTINCT FROM 'DOWN'
                    AND (o.state_reset_at IS NULL OR h.collected_at >= o.state_reset_at)
                    AND (o.last_read_at IS NULL OR h.collected_at <= o.last_read_at)
                GROUP BY o.id
            ), starts AS (
                SELECT o.id, MIN(h.collected_at) AS first_down
                FROM offline o JOIN fiber_onu_history h ON h.onu_id = o.id
                LEFT JOIN boundaries b ON b.id = o.id
                WHERE h.operational_state = 'DOWN'
                    AND (b.last_other IS NULL OR h.collected_at > b.last_other)
                    AND (o.state_reset_at IS NULL OR h.collected_at >= o.state_reset_at)
                    AND (o.last_read_at IS NULL OR h.collected_at <= o.last_read_at)
                GROUP BY o.id
            )
            SELECT o.host_id, o.onu_index, o.last_read_at,
                   COALESCE(NULLIF(TRIM(o.erp_login), ''), NULLIF(TRIM(o.mac), ''),
                            NULLIF(TRIM(o.serial_number), ''), o.onu_index) AS login,
                   COALESCE(s.first_down, o.last_read_at) AS offline_since
            FROM offline o LEFT JOIN starts s ON s.id = o.id
            """, (rs, index) -> {
                Long since = rs.getObject("offline_since", Long.class);
                Long lastRead = rs.getObject("last_read_at", Long.class);
                String hostId = rs.getString("host_id");
                Long days = since == null ? null : Math.max(0, Duration.between(Instant.ofEpochMilli(since), now).toDays());
                return new Row(rs.getString("login"), names.getOrDefault(hostId, hostId),
                    rs.getString("onu_index").replace(":", " - "), since, date(since), days, lastRead, date(lastRead));
            });
        rows.sort(Comparator.comparing(Row::offlineSince, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(Row::olt, String.CASE_INSENSITIVE_ORDER)
            .thenComparing(Row::position).thenComparing(Row::login));
        return new Result(rows);
    }

    private String date(Long time) {
        return time == null ? "—" : ReportPdf.date(Instant.ofEpochMilli(time), zone);
    }

    static ReportPdf.Document pdf(Result result, ReportPdf.Issuance issuance) {
        var report = ReportCatalog.OFFLINE_ONUS;
        return ReportPdf.render(new ReportPdf.Definition(report.id(), report.name(),
            "Estado da última coleta; dias completos desde o primeiro DOWN da sequência registrada.",
            ReportPdf.Orientation.LANDSCAPE,
            List.of(new ReportPdf.Indicator("ONUs offline", ReportPdf.number(result.rows().size()))),
            "ONUs com última leitura DOWN",
            List.of(new ReportPdf.Column("Login/MAC/Serial", 24, LEFT),
                new ReportPdf.Column("OLT", 20, LEFT),
                new ReportPdf.Column("PON/Número", 12, LEFT),
                new ReportPdf.Column("Offline desde", 18, CENTER),
                new ReportPdf.Column("Dias offline", 9, CENTER),
                new ReportPdf.Column("Última leitura", 17, CENTER)),
            result.rows().stream().map(row -> List.of(row.login(), row.olt(), row.position(),
                row.offlineSinceLabel(), row.days() == null ? "—" : ReportPdf.number(row.days()), row.lastReadLabel())).toList(),
            "Nenhuma ONU offline na última coleta.", "Total de ONUs: " + ReportPdf.number(result.rows().size())), issuance);
    }
}
