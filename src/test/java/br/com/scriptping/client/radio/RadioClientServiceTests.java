package br.com.scriptping.client.radio;

import br.com.scriptping.accesspoint.AccessPointRepository;
import br.com.scriptping.equipment.EquipmentProvider;
import br.com.scriptping.ixc.IxcClient;
import br.com.scriptping.zabbix.Host;
import br.com.scriptping.zabbix.ZabbixService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RadioClientServiceTests {
    private static final String MAC = "AA:BB:CC:DD:EE:FF";
    private final Host host = new Host("ap", "AP", "192.0.2.1", List.of(new Host.Group("g", "Grupo")));
    private JdbcTemplate db;
    private RadioClientService service;
    private AccessPointRepository aps;
    private ZabbixService inventory;
    private IxcClient ixc;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
            + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
        db = new JdbcTemplate(source);
        var mapper = new ObjectMapper();
        aps = new AccessPointRepository(db, mapper);
        aps.add(host);
        inventory = mock(ZabbixService.class);
        when(inventory.hosts()).thenReturn(List.of(host));
        ixc = mock(IxcClient.class);
        service = new RadioClientService(db, new TransactionTemplate(new DataSourceTransactionManager(source)),
            mapper, inventory, aps, ixc);
    }

    private RadioCollection.Sample sample(long at, String signal, String... names) {
        return new RadioCollection.Sample(at, MAC,
            Map.of("mac-address", MAC, "signal-strength", "-90", "tx-signal-strength", signal), List.of(names));
    }

    private RadioCollection.Batch batch(String execution, long at, String... names) {
        var first = sample(at, "-60", names);
        var last = sample(at + 1000, "-80", names);
        return new RadioCollection.Batch(execution, host.id(), host.name(), at + 2000, List.of(first),
            List.of(first, last), List.of(),
            new EquipmentProvider.Snapshot(last.at(), List.of(last.raw()), null), true);
    }

    @Test void oneRowContainsWirelessAndIcmpAndRetryDoesNotDuplicateIt() {
        var batch = batch("execution", 100, "alice");
        var ping = new RadioCollection.Latency(MAC, 1600L, Map.of("latency", 2d, "loss", 10d, "total", 30));
        var measured = new RadioCollection.Batch(batch.id(), batch.host(), batch.hostName(), batch.touchedAt(),
            batch.discovered(), batch.samples(), List.of(ping), batch.snapshot(), batch.ixcAvailable());
        service.persistCollection(measured);
        service.persistCollection(measured);

        assertThat(service.list()).singleElement().satisfies(client -> {
            var history = service.history(client.get("id").toString(), 0);
            assertThat(history).singleElement().isEqualTo(client.get("latest"));
            assertThat(history.getFirst().get("latency")).isEqualTo(Map.of(
                "tested_at", 1600L, "data", Map.of("latency", 2d, "loss", 10d, "total", 30)));
            var data = (Map<?, ?>) history.getFirst().get("data");
            assertThat(((Map<?, ?>) data.get("metrics")).get("signal")).isEqualTo(Map.of("mean", -70d, "count", 2));
        });
        assertThat(aps.all().getFirst().lastCollectedAt()).isEqualTo(2100);
        aps.wirelessObservation(host.id(), new EquipmentProvider.Snapshot(4100, List.of(), null));
        assertThat(aps.all().getFirst().lastCollectedAt()).isEqualTo(2100);
        assertThat(aps.latestReadings(host.id()).wireless().measuredAt()).isEqualTo(4100);
    }

    @Test void scanUpdatesTheExistingMacAndKeepsItsHistory() {
        service.persistCollection(batch("first", 100));
        String clientId = service.list().getFirst().get("id").toString();

        service.persistCollection(batch("second", 5100, "alice"));
        service.persistCollection(batch("third", 10100, "bob"));
        service.persistCollection(batch("fourth", 15100, "alice", "bob"));

        assertThat(service.list()).singleElement().satisfies(client -> {
            assertThat(client).containsEntry("id", clientId).containsEntry("login", null);
            assertThat(service.historyCount(clientId)).isEqualTo(4);
        });
    }

    @Test void manualLinkUpdatesTheSameMacAndAConfirmedScanTakesPriority() {
        service.persistCollection(batch("first", 100));
        String clientId = service.list().getFirst().get("id").toString();

        doThrow(new org.springframework.web.server.ResponseStatusException(
            org.springframework.http.HttpStatus.CONFLICT, "O contrato está inativo."))
            .when(ixc).validateActiveContractLogin(eq("invalid"), any());
        assertThatThrownBy(() -> service.linkLogin(clientId, "invalid", message -> {}))
            .hasMessageContaining("O contrato está inativo.");
        assertThat(service.list().getFirst().get("login")).isNull();

        service.linkLogin(clientId, "alice", message -> {});
        service.linkLogin(clientId, "alice-altered", message -> {});
        service.persistCollection(batch("second", 5100));
        assertThat(service.list().getFirst()).containsEntry("login", "alice-altered");

        service.persistCollection(batch("third", 10100, "bob"));
        assertThat(service.list().getFirst()).containsEntry("login", "bob");
        var unavailable = batch("fourth", 15100);
        service.persistCollection(new RadioCollection.Batch(unavailable.id(), unavailable.host(),
            unavailable.hostName(), unavailable.touchedAt(), unavailable.discovered(), unavailable.samples(),
            unavailable.tests(), unavailable.snapshot(), false));
        assertThat(service.list().getFirst()).containsEntry("login", "bob");

        db.update("UPDATE radio_client SET future_login = ? WHERE id = ?", "legacy-login", clientId);
        service.persistCollection(batch("fifth", 20100));
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(db.getDataSource());
        assertThat(service.list()).singleElement().satisfies(client -> {
            assertThat(client).containsEntry("id", clientId).containsEntry("login", null);
            assertThat(service.historyCount(clientId)).isEqualTo(5);
        });
    }

    @Test void schemaConsolidatesSplitHistoryUnderTheExistingMac() {
        service.persistCollection(batch("first", 100));
        service.persistCollection(batch("second", 5100));
        String clientId = service.list().getFirst().get("id").toString();
        db.update("INSERT INTO radio_client (id, login, created_at) VALUES (?, ?, ?)", "legacy", "alice", 5100);
        db.update("UPDATE radio_collection SET client_id = ? WHERE execution_id = ?", "legacy", "second");

        var schema = new ResourceDatabasePopulator(new ClassPathResource("schema.sql"));
        schema.execute(db.getDataSource());
        schema.execute(db.getDataSource());

        assertThat(service.list()).singleElement().satisfies(client -> {
            assertThat(client).containsEntry("id", clientId).containsEntry("login", "alice");
            assertThat(service.historyCount(clientId)).isEqualTo(2);
        });
    }

    @Test void disconnectedClientHasOneDownCollectionWithoutInventedMetrics() {
        var batch = batch("execution", 100);
        service.persistCollection(new RadioCollection.Batch(batch.id(), batch.host(), batch.hostName(), batch.touchedAt(),
            batch.discovered(), batch.samples(), List.of(new RadioCollection.Latency(MAC, 160L, Map.of("loss", 100d))),
            new EquipmentProvider.Snapshot(1200, List.of(), null), batch.ixcAvailable()));
        var client = service.list().getFirst();
        assertThat(service.history(client.get("id").toString(), 0)).singleElement().satisfies(collection -> {
            assertThat(collection).doesNotContainKey("latency");
            assertThat(collection).containsEntry("status", "DOWN").containsEntry("observed_from", 1200L)
                .containsEntry("observed_to", 1200L);
            assertThat(collection.get("data")).isEqualTo(Map.of("apName", host.name()));
        });
    }

    private RadioCollection.Batch scan(String execution, long at, String mac, String login,
            Set<String> active, List<IxcClient.Login> directory) {
        var samples = mac == null ? List.<RadioCollection.Sample>of() : List.of(new RadioCollection.Sample(at,
            mac, Map.of("mac-address", mac, "signal", "-60"), login == null ? List.of() : List.of(login)));
        return new RadioCollection.Batch(execution, host.id(), host.name(), at + 1, samples, samples, List.of(),
            new EquipmentProvider.Snapshot(at, samples.stream().map(RadioCollection.Sample::raw).toList(), null),
            active != null, active, directory);
    }

    private IxcClient.Login login(String mac, String name) throws Exception {
        var constructor = IxcClient.Login.class.getDeclaredConstructor(com.fasterxml.jackson.databind.JsonNode.class, String.class);
        constructor.setAccessible(true);
        return constructor.newInstance(new ObjectMapper().createObjectNode().put("login", name), mac);
    }

    @Test void equipmentReplacementJoinsHistoryAndSurvivesSchemaRestart() throws Exception {
        String replacement = "AA:BB:CC:DD:EE:01";
        service.persistCollection(scan("first", 100, MAC, "alice", Set.of("alice"), List.of(login(MAC, "alice"))));
        String id = service.list().getFirst().get("id").toString();
        service.persistCollection(scan("second", 200, replacement, "alice", Set.of("alice"), List.of(login(replacement, "alice"))));
        var schema = new ResourceDatabasePopulator(new ClassPathResource("schema.sql"));
        schema.execute(db.getDataSource());
        assertThat(service.list()).singleElement().satisfies(client -> {
            assertThat(client).containsEntry("id", id).containsEntry("login", "alice")
                .containsEntry("provisional_mac", replacement).containsEntry("status", "UP");
            assertThat(service.history(id, 0)).extracting(row -> row.get("mac")).containsExactly(replacement, MAC);
        });
    }

    @Test void emptyWirelessMarksKnownClientDownAndExpiredLoginIsRemovedEvenOffline() throws Exception {
        service.persistCollection(scan("first", 100, MAC, "alice", Set.of("alice"), List.of(login(MAC, "alice"))));
        String id = service.list().getFirst().get("id").toString();
        var empty = scan("empty", 200, null, null, null, List.of());
        service.persistCollection(empty);
        service.persistCollection(empty);
        assertThat(service.list().getFirst()).containsEntry("login", "alice").containsEntry("status", "DOWN");
        service.persistCollection(scan("expired", 300, null, null, Set.of(), List.of()));
        assertThat(service.list().getFirst()).containsEntry("login", null).containsEntry("status", "DOWN");
        assertThat(service.historyCount(id)).isEqualTo(3);
        assertThat(service.history(id, 0)).extracting(row -> row.get("status")).containsExactly("DOWN", "DOWN", "UP");
        assertThat(service.history(id, 0).getFirst()).containsEntry("observed_to", 300L).doesNotContainKey("latency");
        assertThat(service.list().getFirst().get("latest")).isEqualTo(service.history(id, 0).getFirst());
        service.persistCollection(scan("back", 400, MAC, null, Set.of(), List.of()));
        assertThat(service.list().getFirst()).containsEntry("status", "UP");
        assertThat(service.history(id, 0)).extracting(row -> row.get("status")).containsExactly("UP", "DOWN", "DOWN", "UP");
        assertThat(service.history(id, 0, "operational", false)).extracting(row -> row.get("status"))
            .containsExactly("DOWN", "DOWN", "UP", "UP");
    }

    @Test void offlineClientCanBecomeLinkedWithDownHistoryWithoutWirelessMetrics() throws Exception {
        service.persistCollection(scan("first", 100, MAC, null, Set.of(), List.of()));
        service.persistCollection(scan("empty", 200, null, null, Set.of("alice"), List.of(login(MAC, "alice"))));
        assertThat(service.list().getFirst()).containsEntry("login", "alice").containsEntry("status", "DOWN");
    }

    @Test void clientMovingBetweenApsIsNotMarkedDownByTheFormerAp() throws Exception {
        var other = new Host("other", "Other AP", "192.0.2.2", List.of());
        aps.add(other);
        when(inventory.hosts()).thenReturn(List.of(host, other));
        var directory = List.of(login(MAC, "alice"));
        service.persistCollection(scan("first", 100, MAC, "alice", Set.of("alice"), directory));
        var batch = scan("move", 200, MAC, "alice", Set.of("alice"), directory);
        service.persistCollection(new RadioCollection.Batch(batch.id(), other.id(), other.name(), batch.touchedAt(),
            batch.discovered(), batch.samples(), batch.tests(), batch.snapshot(), true, batch.activeLogins(), directory));
        service.persistCollection(scan("old-ap-empty", 300, null, null, Set.of("alice"), directory));
        assertThat(service.list()).singleElement().satisfies(client -> {
            assertThat(client).containsEntry("status", "UP").containsEntry("status_host", other.id());
            assertThat(service.historyCount(client.get("id").toString())).isEqualTo(2);
        });
    }

    @Test void inventoryOnlyRefreshDoesNotReplaceExistingHistoricalMeasurements() throws Exception {
        var directory = List.of(login(MAC, "alice"));
        service.persistCollection(scan("first", 100, MAC, "alice", Set.of("alice"), directory));
        var batch = scan("fallback", 200, MAC, "alice", Set.of("alice"), directory);
        service.persistInventory(batch);
        var client = service.list().getFirst();
        assertThat(client).containsEntry("status", "UP");
        assertThat(service.historyCount(client.get("id").toString())).isEqualTo(1);
    }

    @Test void inventoryFallbackRecordsDownWhenInitialWirelessIsValidAndClientIsAbsent() {
        service.persistCollection(scan("first", 100, MAC, null, null, List.of()));
        var empty = scan("fallback", 200, null, null, null, List.of());
        service.persistInventory(empty);
        service.persistInventory(empty);
        var client = service.list().getFirst();
        assertThat(client).containsEntry("status", "DOWN");
        assertThat(service.history(client.get("id").toString(), 0)).extracting(row -> row.get("status"))
            .containsExactly("DOWN", "UP");
        service.persistCollection(scan("stale", 150, null, null, null, List.of()));
        assertThat(service.historyCount(client.get("id").toString())).isEqualTo(2);
    }

    @Test void inventoryFallbackRecordsRecoveryOfPreviouslyDownClient() {
        service.persistCollection(scan("first", 100, MAC, null, null, List.of()));
        service.persistInventory(scan("down", 200, null, null, null, List.of()));
        service.persistInventory(scan("recovered", 300, MAC, null, null, List.of()));
        service.persistInventory(scan("down-again", 400, null, null, null, List.of()));
        var client = service.list().getFirst();
        assertThat(client).containsEntry("status", "DOWN");
        assertThat(service.history(client.get("id").toString(), 0)).extracting(row -> row.get("status"))
            .containsExactly("DOWN", "UP", "DOWN", "UP");
    }

    @Test void migrationMergesPreviouslyDuplicatedLoginsWithoutDroppingHistory() throws Exception {
        String replacement = "AA:BB:CC:DD:EE:01";
        service.persistCollection(scan("first", 100, MAC, "alice", Set.of("alice"), List.of(login(MAC, "alice"))));
        service.persistCollection(scan("second", 200, replacement, null, null, List.of()));
        db.execute("DROP INDEX idx_radio_client_unique_login");
        db.update("UPDATE radio_client SET login = 'alice'");
        var schema = new ResourceDatabasePopulator(new ClassPathResource("schema.sql"));
        schema.execute(db.getDataSource());
        schema.execute(db.getDataSource());
        assertThat(service.list()).singleElement().satisfies(client -> {
            assertThat(client).containsEntry("provisional_mac", replacement);
            assertThat(service.historyCount(client.get("id").toString())).isEqualTo(3);
            assertThat(service.history(client.get("id").toString(), 0)).extracting(row -> row.get("status"))
                .containsExactlyInAnyOrder("UP", "UP", "DOWN");
        });
    }

    @Test void historyIsPaginatedAndFilteredByVisibleApAndRemovedWithClient() {
        for (int i = 1; i <= 11; i++) service.persistCollection(batch("execution-" + i, i * 5000L, "alice"));
        String client = service.list().getFirst().get("id").toString();
        assertThat(service.history(client, 0)).hasSize(10);
        assertThat(service.history(client, 1)).hasSize(1);
        when(inventory.hosts()).thenReturn(List.of());
        assertThat(service.list()).isEmpty();
        assertThat(service.historyCount(client)).isZero();
        assertThat(service.delete(List.of(client))).isEqualTo(1);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM radio_collection", Long.class)).isZero();
    }
}
