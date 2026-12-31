package br.com.scriptping.notifications;

import br.com.scriptping.zabbix.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClient;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.*;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class NotificationServiceTests {
    @Test void incrementalQueryIncludesShortLivedEventsOnlyForAuthorizedHosts() {
        var builder = RestClient.builder();
        var api = MockRestServiceServer.bindTo(builder).build();
        String url = "https://zabbix.invalid/api_jsonrpc.php";
        var client = new ZabbixClient(url, "monitor", "test");
        ReflectionTestUtils.setField(client, "client", builder.build());
        api.expect(jsonPath("$.method").value("apiinfo.version"))
            .andRespond(withSuccess("{\"result\":\"6.0.32\"}", MediaType.APPLICATION_JSON));
        api.expect(jsonPath("$.method").value("user.login"))
            .andRespond(withSuccess("{\"result\":\"session\"}", MediaType.APPLICATION_JSON));
        api.expect(jsonPath("$.method").value("event.get"))
            .andExpect(jsonPath("$.auth").value("session"))
            .andExpect(jsonPath("$.params.eventid_from").value("101"))
            .andExpect(jsonPath("$.params.time_from").value(12344))
            .andRespond(withSuccess("""
                {"result":[{"eventid":"101","clock":"12345","name":"Link","severity":"4","r_eventid":"102",
                  "hosts":[{"hostid":"1"},{"hostid":"2"}]}]}
                """, MediaType.APPLICATION_JSON));
        var result = client.openings(url, List.of(new Host("1", "POP", "", List.of())), 100, 12344000);
        assertThat(result).containsExactly(new ZabbixClient.Opening(101, 12345000, "Link", 4, "POP"));
        api.verify();
    }

    @Test void rolloutEnablesExistingUsersOnceAndPreservesCustomSettings() {
        var database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
            .addScript("schema.sql").build();
        try {
            var db = new JdbcTemplate(database);
            db.update("INSERT INTO app_user(name,username,role,created_at) VALUES('A','a','USER',1),('B','b','USER',1)");
            db.update("""
                INSERT INTO notification_settings(user_id,enabled,levels,sound,volume,enabled_since)
                VALUES(1,FALSE,8,'gota',25,1)
                """);
            var schema = new ResourceDatabasePopulator(new ClassPathResource("schema.sql"));
            schema.execute(database);
            var service = new NotificationService(db, new TransactionTemplate(new DataSourceTransactionManager(database)),
                mock(ZabbixClient.class), mock(ZabbixSettings.class));
            assertThat(service.preferences(1)).isEqualTo(new NotificationService.Preferences(true, Set.of(3), "gota", 25));
            assertThat(service.preferences(2)).isEqualTo(new NotificationService.Preferences(true, Set.of(4, 5), "cristal", 70));
            String query = "SELECT enabled_since FROM notification_settings ORDER BY user_id";
            var starts = db.queryForList(query, Long.class);
            assertThat(starts).hasSize(2).allMatch(time -> time > 1);
            schema.execute(database);
            assertThat(db.queryForList(query, Long.class)).isEqualTo(starts);
        } finally {
            database.shutdown();
        }
    }

    @Test void collectionIsTransactionalAndReadStateIsPersonal() {
        var database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
            .addScript("schema.sql").build();
        try {
            var db = new JdbcTemplate(database);
            db.update("INSERT INTO app_user(name,username,role,created_at) VALUES('A','a','USER',1),('B','b','USER',1)");
            var client = mock(ZabbixClient.class);
            var settings = mock(ZabbixSettings.class);
            var hosts = List.of(new Host("1", "POP", "127.0.0.1", List.of()));
            when(settings.current()).thenReturn(new ZabbixSettings.State("url", "", "", Set.of(), Set.of(), hosts, null));
            var service = new NotificationService(db, new TransactionTemplate(new DataSourceTransactionManager(database)),
                client, settings);
            assertThat(service.preferences(1)).isEqualTo(new NotificationService.Preferences(true, Set.of(4, 5), "cristal", 70));
            for (String sound : List.of("cristal", "elo", "gota", "pulso", "radar", "digital")) {
                var prefs = new NotificationService.Preferences(true, Set.of(4, 5), sound, 40);
                assertThat(prefs.valid()).isTrue();
                service.save(1, prefs);
                assertThat(service.preferences(1)).isEqualTo(prefs);
            }
            service.save(2, new NotificationService.Preferences(true, Set.of(5), "soft", 70));
            db.update("INSERT INTO app_user(name,username,role,created_at) VALUES('C','c','USER',?)", System.currentTimeMillis());
            long now = System.currentTimeMillis();
            var high = new ZabbixClient.Opening(10, now, "High", 4, "POP");
            var disaster = new ZabbixClient.Opening(11, now, "Disaster", 5, "POP");
            when(client.openings(eq("url"), eq(hosts), eq(0L), anyLong()))
                .thenReturn(List.of(high, high)).thenReturn(List.of(high, disaster));
            assertThatThrownBy(service::collect).isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
            assertThat(service.inbox(1, false, Long.MAX_VALUE, 0, false).unread()).isZero();
            service.collect();
            service.collect();
            verify(client).openings(eq("url"), eq(hosts), eq(11L), anyLong());
            var inbox = service.inbox(1, false, Long.MAX_VALUE, 0, true);
            assertThat(inbox.unread()).isEqualTo(2);
            assertThat(inbox.items()).extracting(NotificationService.Item::title).containsExactly("Disaster", "High");
            assertThat(service.inbox(2, false, Long.MAX_VALUE, 0, false).unread()).isOne();
            assertThat(service.unreadCount(3)).isEqualTo(2);
            service.save(3, new NotificationService.Preferences(false, Set.of(), "cristal", 70));
            assertThat(service.preferences(3).enabled()).isTrue();
            service.save(1, new NotificationService.Preferences(true, Set.of(), "digital", 40));
            service.save(2, new NotificationService.Preferences(true, Set.of(), "soft", 70));
            clearInvocations(client);
            service.collect();
            verifyNoInteractions(client);
            assertThat(service.unreadCount(1)).isEqualTo(2);
            assertThat(service.unreadCount(2)).isOne();
            service.read(1, inbox.latest(), false);
            assertThat(service.inbox(1, false, Long.MAX_VALUE, 0, false).unread()).isOne();
            service.read(1, inbox.latest(), true);
            assertThat(service.inbox(1, true, Long.MAX_VALUE, 0, false).items()).hasSize(2);
            db.update("UPDATE user_notification SET read_at=1 WHERE user_id=1");
            service.cleanup();
            assertThat(service.inbox(1, true, Long.MAX_VALUE, 0, false).items()).isEmpty();
            assertThat(service.inbox(2, false, Long.MAX_VALUE, 0, false).unread()).isOne();
        } finally {
            database.shutdown();
        }
    }
}
