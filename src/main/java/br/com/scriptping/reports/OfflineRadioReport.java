package br.com.scriptping.reports;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import static br.com.scriptping.reports.ReportPdf.Alignment.*;

@Service
class OfflineRadioReport {
    private final JdbcTemplate jdbc;
    private final ZoneId zone;

    OfflineRadioReport(JdbcTemplate jdbc, @Value("${spring.jackson.time-zone:America/Sao_Paulo}") String zone) {
        this.jdbc = jdbc;
        this.zone = ZoneId.of(zone);
    }

    record Row(String login, String ap, Long offlineSince, String offlineSinceLabel,
               Long days, Long lastReadAt, String lastReadLabel) {}

    record Result(List<Row> rows) {}

    Result generate(Instant now) {
        // The current registration determines DOWN. Histories merged after a MAC/AP change
        // must not extend an outage of the current equipment; unknown readings end a sequence.
        var rows = jdbc.query("""
            WITH offline AS (
                SELECT * FROM radio_client WHERE status = 'DOWN'
            ), boundaries AS (
                SELECT o.id, MAX(h.observed_to) AS last_other
                FROM offline o JOIN radio_collection h ON h.client_id = o.id
                WHERE (h.status IS DISTINCT FROM 'DOWN' OR h.mac IS DISTINCT FROM o.provisional_mac
                    OR h.host_id IS DISTINCT FROM o.status_host)
                    AND (o.status_at IS NULL OR h.observed_to <= o.status_at)
                GROUP BY o.id
            ), starts AS (
                SELECT o.id, MIN(h.observed_to) AS first_down, MAX(h.observed_to) AS last_down
                FROM offline o JOIN radio_collection h ON h.client_id = o.id
                LEFT JOIN boundaries b ON b.id = o.id
                WHERE h.status = 'DOWN' AND h.mac = o.provisional_mac AND h.host_id = o.status_host
                    AND (b.last_other IS NULL OR h.observed_to > b.last_other)
                    AND (o.status_at IS NULL OR h.observed_to <= o.status_at)
                GROUP BY o.id
            )
            SELECT COALESCE(NULLIF(TRIM(o.login), ''), NULLIF(TRIM(o.provisional_mac), ''), o.id) AS login,
                   COALESCE(NULLIF(TRIM(ap.host_name), ''), o.status_host, '—') AS ap,
                   COALESCE(s.first_down, o.status_at) AS offline_since,
                   COALESCE(o.status_at, s.last_down) AS last_read_at
            FROM offline o LEFT JOIN starts s ON s.id = o.id
                LEFT JOIN access_point ap ON ap.host_id = o.status_host
            """, (rs, index) -> {
                Long since = rs.getObject("offline_since", Long.class);
                Long last = rs.getObject("last_read_at", Long.class);
                Long days = since == null ? null : Math.max(0, Duration.between(Instant.ofEpochMilli(since), now).toDays());
                return new Row(rs.getString("login"), rs.getString("ap"), since, date(since), days, last, date(last));
            });
        rows.sort(Comparator.comparing(Row::offlineSince, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(Row::ap, String.CASE_INSENSITIVE_ORDER).thenComparing(Row::login));
        return new Result(rows);
    }

    private String date(Long time) {
        return time == null ? "—" : ReportPdf.date(Instant.ofEpochMilli(time), zone);
    }

    static ReportPdf.Document pdf(Result result, ReportPdf.Issuance issuance) {
        var report = ReportCatalog.OFFLINE_RADIO;
        return ReportPdf.render(new ReportPdf.Definition(report.id(), report.name(),
            "Estado da última coleta; dias completos desde o primeiro DOWN da sequência registrada.",
            ReportPdf.Orientation.LANDSCAPE,
            List.of(new ReportPdf.Indicator(report.name(), ReportPdf.number(result.rows().size()))),
            "Clientes rádio com última leitura DOWN",
            List.of(new ReportPdf.Column("Login/MAC", 27, LEFT),
                new ReportPdf.Column("Access Point", 25, LEFT),
                new ReportPdf.Column("Offline desde", 19, CENTER),
                new ReportPdf.Column("Dias offline", 10, CENTER),
                new ReportPdf.Column("Última leitura", 19, CENTER)),
            result.rows().stream().map(row -> List.of(row.login(), row.ap(), row.offlineSinceLabel(),
                row.days() == null ? "—" : ReportPdf.number(row.days()), row.lastReadLabel())).toList(),
            "Nenhum cliente rádio offline na última coleta.", "Total de clientes: " + ReportPdf.number(result.rows().size())), issuance);
    }
}
