package br.com.scriptping.reports;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.assertj.core.api.Assertions.assertThat;

class OfflineRadioReportTests {
    private static final Instant NOW = Instant.parse("2026-12-20T15:00:00Z");

    @Test
    void reportsOnlyDownClientsAndTheirCurrentRecordedOutage() {
        var data = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(data);
        var db = new JdbcTemplate(data);
        db.update("INSERT INTO access_point(host_id, host_name, created_at, updated_at) VALUES ('ap1', 'AP Centro', 0, 0), ('ap2', 'AP Norte', 0, 0)");
        client(db, "1", "cliente.1", "DOWN", "ap1", day(1));
        client(db, "2", null, "DOWN", "ap2", day(1));
        client(db, "3", "recuperado", "UP", "ap1", day(1));
        client(db, "4", "desconhecido", null, "ap1", day(1));
        client(db, "5", "sem.historico", "DOWN", "ap1", day(1));
        client(db, "6", "sem.data", "DOWN", "ap1", null);
        client(db, "7", "troca.mac", "DOWN", "ap1", day(1));
        client(db, "8", "troca.ap", "DOWN", "ap2", day(1));
        client(db, "9", "estado.legado", "DOWN", "ap1", day(1));
        history(db, "1", "ap1", mac("1"), 20, "DOWN");
        history(db, "1", "ap1", mac("1"), 10, "UP");
        history(db, "1", "ap1", mac("1"), 3, "DOWN");
        history(db, "1", "ap1", mac("1"), 1, "DOWN");
        history(db, "1", "ap1", mac("1"), 0, "UP"); // newer than the saved status
        history(db, "2", "ap2", mac("2"), 7, "DOWN");
        history(db, "2", "ap2", mac("2"), 1, "DOWN");
        history(db, "3", "ap1", mac("3"), 5, "DOWN");
        history(db, "7", "ap1", "00:00:00:00:ff:ff", 12, "DOWN");
        history(db, "7", "ap1", mac("7"), 2, "DOWN");
        history(db, "8", "ap1", mac("8"), 12, "DOWN");
        history(db, "8", "ap2", mac("8"), 2, "DOWN");
        history(db, "9", "ap1", mac("9"), 12, "DOWN");
        history(db, "9", "ap1", mac("9"), 5, null);
        history(db, "9", "ap1", mac("9"), 1, "DOWN");
        var result = new OfflineRadioReport(db, "America/Sao_Paulo").generate(NOW);
        assertThat(result.rows()).extracting(OfflineRadioReport.Row::login).containsExactly(
            mac("2"), "cliente.1", "troca.mac", "troca.ap", "estado.legado", "sem.historico", "sem.data");
        assertThat(result.rows()).extracting(OfflineRadioReport.Row::days).containsExactly(7L, 3L, 2L, 2L, 1L, 1L, null);
        assertThat(result.rows().getFirst().ap()).isEqualTo("AP Norte");
        assertThat(result.rows().getFirst().offlineSinceLabel()).isEqualTo("13/12/2026 12:00:00");
        assertThat(result.rows().getFirst().lastReadLabel()).isEqualTo("19/12/2026 12:00:00");
    }

    private static long day(long days) { return NOW.minus(days, ChronoUnit.DAYS).toEpochMilli(); }
    private static String mac(String id) { return "00:00:00:00:00:0" + id; }

    private static void client(JdbcTemplate db, String id, String login, String status, String ap, Long at) {
        db.update("INSERT INTO radio_client(id, login, provisional_mac, created_at, status, status_host, status_at) VALUES (?, ?, ?, 0, ?, ?, ?)",
            id, login, mac(id), status, ap, at);
    }

    private static void history(JdbcTemplate db, String client, String ap, String mac, long days, String status) {
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO radio_collection(id, execution_id, client_id, host_id, mac, observed_from, observed_to, data, status) VALUES (?, ?, ?, ?, ?, ?, ?, '{}', ?)",
            id, id, client, ap, mac, day(days), day(days), status);
    }
}
