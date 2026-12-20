package br.com.scriptping.reports;

import br.com.scriptping.hosts.HostRepository;
import br.com.scriptping.hosts.ManagedHost;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class OfflineOnuReportTests {
    @Test
    void countsOnlyTheCurrentOfflineSequenceUsingStableIdentity() {
        var data = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(data);
        var jdbc = new JdbcTemplate(data);
        jdbc.update("INSERT INTO app_host(host_id, payload, synced_at) VALUES ('42', '{}', 0)");
        jdbc.update("INSERT INTO fiber_olt(host_id) VALUES ('42')");
        var now = Instant.parse("2026-12-20T15:00:00Z");
        long last = now.minus(1, ChronoUnit.DAYS).toEpochMilli();
        // Duplicate MACs at different positions, recovered ONU, absent ONU and unknown state.
        jdbc.update("""
            INSERT INTO fiber_onu(id, host_id, onu_index, present, operational_state, mac, erp_login, last_read_at)
            VALUES (1, '42', '1:2', TRUE, 'DOWN', 'AA', 'cliente.1', ?),
                   (2, '42', '2:2', TRUE, 'DOWN', 'AA', NULL, ?),
                   (3, '42', '2:3', TRUE, 'UP', 'BB', NULL, ?),
                   (4, '42', '2:4', FALSE, 'DOWN', 'CC', NULL, ?),
                   (5, '42', '2:5', TRUE, NULL, 'DD', NULL, ?),
                   (6, '42', '2:6', TRUE, 'DOWN', 'EE', NULL, ?),
                   (7, '42', '2:7', TRUE, 'DOWN', 'FF', NULL, NULL),
                   (8, '42', '2:8', TRUE, 'DOWN', 'GG', NULL, ?)
            """, last, last, last, last, last, last, last);
        history(jdbc, now, 1, 20, "DOWN");
        history(jdbc, now, 1, 10, "UP");
        history(jdbc, now, 1, 3, "DOWN");
        history(jdbc, now, 1, 1, "DOWN");
        history(jdbc, now, 2, 7, "DOWN");
        history(jdbc, now, 2, 1, "DOWN");
        history(jdbc, now, 3, 5, "DOWN");
        history(jdbc, now, 8, 10, "DOWN");
        jdbc.update("UPDATE fiber_onu SET state_reset_at = ? WHERE id = 8", now.minus(2, ChronoUnit.DAYS).toEpochMilli());
        history(jdbc, now, 8, 1, "DOWN");

        var hosts = mock(HostRepository.class);
        var host = mock(ManagedHost.class);
        when(host.id()).thenReturn("42");
        when(host.visibleName()).thenReturn("OLT Centro");
        when(hosts.all()).thenReturn(List.of(host));

        var report = new OfflineOnuReport(jdbc, hosts, "America/Sao_Paulo").generate(now);
        assertThat(report.rows()).extracting(OfflineOnuReport.Row::login)
            .containsExactly("AA", "cliente.1", "EE", "GG", "FF");
        assertThat(report.rows()).extracting(OfflineOnuReport.Row::days)
            .containsExactly(7L, 3L, 1L, 1L, null);
        assertThat(report.rows().getFirst().olt()).isEqualTo("OLT Centro");
        assertThat(report.rows().getFirst().position()).isEqualTo("2 - 2");
        assertThat(report.rows().getFirst().offlineSinceLabel()).isEqualTo("13/12/2026 12:00:00");
        assertThat(report.rows().getFirst().lastReadLabel()).isEqualTo("19/12/2026 12:00:00");
    }

    private static void history(JdbcTemplate jdbc, Instant now, long id, long days, String state) {
        jdbc.update("""
            INSERT INTO fiber_onu_history(onu_id, host_id, onu_index, collected_at, operational_state)
            VALUES (?, '42', '1:1', ?, ?)
            """, id, now.minus(days, ChronoUnit.DAYS).toEpochMilli(), state);
    }
}
