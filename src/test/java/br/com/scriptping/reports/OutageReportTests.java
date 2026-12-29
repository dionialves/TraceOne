package br.com.scriptping.reports;

import br.com.scriptping.hosts.HostRepository;
import br.com.scriptping.hosts.ManagedHost;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OutageReportTests {
    @Test
    void averagesTimesAcrossHostsWithValidPingsIncludingHostsWithoutLosses() {
        var db = new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2).generateUniqueName(true).build();
        try {
            var jdbc = new JdbcTemplate(db);
            jdbc.execute("CREATE TABLE ping_aggregation_progress(id INT, complete_through BIGINT)");
            jdbc.execute("CREATE TABLE ping_history_retention(resolution BIGINT, retained_from BIGINT)");
            jdbc.execute("""
                CREATE TABLE ping_aggregate(host_id VARCHAR, target VARCHAR, resolution BIGINT, bucket_at BIGINT,
                    healthy BIGINT, degraded BIGINT, lost BIGINT, errors BIGINT,
                    total_pings BIGINT DEFAULT 60, latency_sum DOUBLE PRECISION DEFAULT 0,
                    last_sample_at BIGINT DEFAULT 0, valid_minutes BIGINT DEFAULT 1,
                    latency_min DOUBLE PRECISION, latency_max DOUBLE PRECISION)
                """);
            long start = Instant.parse("2026-11-01T03:00:00Z").toEpochMilli();
            jdbc.update("INSERT INTO ping_aggregation_progress VALUES (1, ?)", start + 120_000);
            for (long minute : List.of(start, start + 60_000)) {
                jdbc.update("INSERT INTO ping_aggregate(host_id,target,resolution,bucket_at,healthy,degraded,lost,errors) VALUES ('a', '10.0.0.1', 60000, ?, 0, 0, 60, 0)", minute);
                jdbc.update("INSERT INTO ping_aggregate(host_id,target,resolution,bucket_at,healthy,degraded,lost,errors) VALUES ('b', '10.0.0.2', 60000, ?, 0, 60, 0, 0)", minute);
                jdbc.update("INSERT INTO ping_aggregate(host_id,target,resolution,bucket_at,healthy,degraded,lost,errors) VALUES ('c', '10.0.0.3', 60000, ?, 0, 0, 60, 0)", minute);
                jdbc.update("INSERT INTO ping_aggregate(host_id,target,resolution,bucket_at,healthy,degraded,lost,errors) VALUES ('d', '10.0.0.4', 60000, ?, 0, 0, 0, 60)", minute);
            }
            jdbc.execute("""
                CREATE TABLE ping_minute AS SELECT host_id,target,bucket_at AS minute_at,
                    total_pings,healthy,degraded,lost,errors,latency_sum,last_sample_at,latency_min,latency_max
                FROM ping_aggregate WHERE host_id IN ('a','c')
                """);
            // Keep one duplicate from an interrupted copy to verify report totals.
            jdbc.update("DELETE FROM ping_aggregate WHERE host_id='a'");
            new br.com.scriptping.aggregation.LegacyAggregateMigration(db).migrate();
            var hosts = mock(HostRepository.class);
            var inventory = List.of(host("a", "Misto", "Offline"), host("b", "Misto", "Online"),
                host("c", "Offline"), host("d", "Misto"), host("e", "Misto"));
            when(hosts.all()).thenReturn(inventory);
            var report = new OutageReport(jdbc, hosts, "America/Sao_Paulo", 1000);
            var from = LocalDateTime.parse("2026-11-01T00:00");
            var result = report.generate(from, from.plusMinutes(2), OutageReport.Sort.OFFLINE, true);

            assertThat(result.coverage()).isEmpty();
            assertThat(result.rows()).containsExactly(
                new OutageReport.Row("Offline", 0, 120_000, 4, 4),
                new OutageReport.Row("Misto", 60_000, 60_000, 2, 2));
            jdbc.update("INSERT INTO ping_history_retention VALUES (60000,?)", start+60000);
            var partial=report.generate(from,from.plusMinutes(2),OutageReport.Sort.OFFLINE,true);
            assertThat(partial.coverage()).contains("Histórico consolidado parcial");
            assertThat(partial.rows()).containsExactly(new OutageReport.Row("Offline",0,60000,2,2),new OutageReport.Row("Misto",30000,30000,1,1));
        } finally {
            db.shutdown();
        }
    }

    private static ManagedHost host(String id, String... groups) {
        var host = mock(ManagedHost.class);
        when(host.id()).thenReturn(id);
        when(host.groups()).thenReturn(java.util.Arrays.stream(groups)
            .map(name -> new ManagedHost.Choice(name, name)).toList());
        return host;
    }
}
