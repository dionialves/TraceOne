package br.com.scriptping.accesspoint;

import br.com.scriptping.equipment.EquipmentProvider;
import br.com.scriptping.zabbix.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AccessPointTests {
    AccessPointRepository repository;
    JdbcTemplate db;
    AccessPointService service;
    ZabbixService inventory;
    EquipmentProvider provider;
    MockMvc mvc;
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path temp;
    AccessPointSecrets secrets;
    br.com.scriptping.hosts.HostRepository hosts;
    br.com.scriptping.hosts.HostAuthentication authentication;
    br.com.scriptping.hosts.HostConnections connections;
    void local(Host h) {
        hosts.put(new br.com.scriptping.hosts.ManagedHost(h.id(), h.hostname(), h.name(),
            h.groups().stream().map(g -> new br.com.scriptping.hosts.ManagedHost.Choice(g.id(),g.name())).toList(), List.of(), "", h.ip(), "", true, "161", 2, "public", true, "r", true, 0, 0, "unknown", ""));
    }
    AccessPointService.ConfigurationInput valid = new AccessPointService.ConfigurationInput("MikroTik", "reader", "private-secret", 8729, true);
    Host host = new Host("42", "AP Outdoor", "192.0.2.42", List.of());

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
        db = new JdbcTemplate(source);
        repository = new AccessPointRepository(db, new com.fasterxml.jackson.databind.ObjectMapper());
        inventory = mock(ZabbixService.class); provider = mock(EquipmentProvider.class);
        when(inventory.hosts()).thenReturn(List.of(host));
        when(provider.manufacturer()).thenReturn("MikroTik");
        when(provider.capabilities()).thenReturn(Set.of("overview", "wireless"));
        secrets = new AccessPointSecrets(temp.resolve("key").toString());
        hosts = new br.com.scriptping.hosts.HostRepository(new JdbcTemplate(source), new com.fasterxml.jackson.databind.ObjectMapper(), secrets);
        local(host);
        authentication = new br.com.scriptping.hosts.HostAuthentication(hosts, secrets, List.of(provider));
        connections = new br.com.scriptping.hosts.HostConnections(hosts, secrets);
        service = new AccessPointService(repository, inventory, List.of(provider), authentication, connections, hosts);
        mvc = MockMvcBuilders.standaloneSetup(new AccessPointController(service, mock(br.com.scriptping.fiber.OltMonitoring.class))).build();
    }
    @Test void validatesEntireSelectionAndPersistsWithoutDuplicates() {
        assertThrows(ResponseStatusException.class, () -> service.define(List.of("42", "unknown")));
        assertTrue(repository.all().isEmpty());
        service.define(List.of("42", "42")); service.define(List.of("42"));
        assertEquals(1, repository.all().size());
        assertNull(repository.all().getFirst().connectedClients());
        assertTrue(service.candidates().isEmpty());
        var restarted = new AccessPointService(repository, inventory, List.of(provider), authentication, connections, hosts);
        assertEquals("42", restarted.list().getFirst().hostId());
    }
    @Test void inventoryChangesPreserveClassificationAndKnownReadings() {
        service.define(List.of("42"));
        repository.wirelessObservation("42", new EquipmentProvider.Snapshot(123, List.of(), null));
        local(new Host("42", "Novo nome", "192.0.2.43", List.of()));
        when(inventory.hosts()).thenReturn(List.of(new Host("42", "Novo nome", "192.0.2.43", List.of())));
        assertEquals("Novo nome", service.list().getFirst().name());
        when(inventory.hosts()).thenReturn(List.of());
        var row = service.list().getFirst();
        assertFalse(row.available()); assertEquals(0, row.connectedClients());
        assertEquals("Novo nome", service.pageHost("42").name());
        assertThrows(ResponseStatusException.class, () -> service.read("42", "wireless", null));
    }
    @Test void exposesCurrentInventoryGroupsWithoutInventingGroupsForMissingHosts() {
        var groups = List.of(new Host.Group("outdoor", "Outdoor"));
        when(inventory.hosts()).thenReturn(List.of(new Host("42", "AP Outdoor", "192.0.2.42", groups)));
        service.define(List.of("42"));
        assertEquals(groups, service.list().getFirst().groups());
        when(inventory.hosts()).thenReturn(List.of());
        assertTrue(service.list().getFirst().groups().isEmpty());
        assertFalse(service.list().getFirst().available());
    }
    @Test void onlyValidProviderReadingsUpdateClientCounts() {
        service.define(List.of("42"));
        service.save("42", valid);
        when(provider.read(host, "wireless", null)).thenReturn(new EquipmentProvider.Snapshot(123, List.of(Map.of("mac-address", "AA")), ""));
        service.read("42", "wireless", null);
        assertEquals(1, repository.all().getFirst().connectedClients());
        when(provider.read(host, "wireless", null)).thenReturn(new EquipmentProvider.Snapshot(124, List.of(), "Indisponível"));
        service.read("42", "wireless", null);
        assertEquals(1, repository.all().getFirst().connectedClients());
        assertNull(repository.all().getFirst().lastCollectedAt());
    }
    @Test void servesLatestValidWirelessReadingWithoutConnectingToEquipment() throws Exception {
        service.define(List.of("42"));
        mvc.perform(get("/api/ap/42/wireless/latest")).andExpect(status().isNoContent());
        service.save("42", valid);
        when(provider.read(host, "wireless", null)).thenReturn(
            new EquipmentProvider.Snapshot(123, List.of(Map.of("mac-address", "AA", "quality-severity", "2")), null),
            new EquipmentProvider.Snapshot(122, List.of(), null),
            new EquipmentProvider.Snapshot(124, List.of(), "Indisponível"),
            new EquipmentProvider.Snapshot(125, List.of(), null));
        for (int i = 0; i < 3; i++) service.read("42", "wireless", null);
        when(inventory.hosts()).thenReturn(List.of());
        clearInvocations(provider);
        mvc.perform(get("/api/ap/42/wireless/latest"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.measuredAt").value(123))
            .andExpect(jsonPath("$.rows[0]['quality-severity']").value("2"));
        verifyNoInteractions(provider);
        when(inventory.hosts()).thenReturn(List.of(host));
        service.read("42", "wireless", null);
        mvc.perform(get("/api/ap/42/wireless/latest"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.measuredAt").value(125))
            .andExpect(jsonPath("$.rows").isEmpty());
    }
    @Test void panelUsesRegisteredClientHistoryAndRetainsOfflineClientsDuringLiveReading() throws Exception {
        service.define(List.of("42"));
        service.save("42", valid);
        String online = "AA:BB:CC:DD:EE:01", offline = "AA:BB:CC:DD:EE:02";
        for (String[] client : List.of(new String[]{"one", online, "UP", "42"},
                new String[]{"two", offline, "DOWN", "42"}, new String[]{"other", "AA:BB:CC:DD:EE:03", "UP", "43"})) {
            db.update("INSERT INTO radio_client(id, provisional_mac, login, created_at, status, status_host) VALUES (?,?,?,?,?,?)",
                client[0], client[1], client[0], 1L, client[2], client[3]);
        }
        db.update("""
            INSERT INTO radio_collection(id, execution_id, client_id, host_id, mac, observed_from, observed_to, data, status)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, "old", "run1", "one", "42", online, 10L, 20L, """
                {"metrics":{"signal":{"mean":-80}}}
                """, "UP");
        db.update("""
            INSERT INTO radio_collection(id, execution_id, client_id, host_id, mac, observed_from, observed_to, data, status)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, "new", "run2", "one", "42", online, 30L, 40L, """
                {"metrics":{"signal":{"mean":-60},"p-throughput":{"mean":10}}}
                """, "UP");
        db.update("""
            INSERT INTO radio_collection(id, execution_id, client_id, host_id, mac, observed_from, observed_to, data, status)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, "down", "run2", "two", "42", offline, 40L, 40L, "{}", "DOWN");
        clearInvocations(provider);
        mvc.perform(get("/api/ap/42/panel/latest"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.wireless.rows.length()").value(2))
            .andExpect(jsonPath("$.wireless.rows[0]['avg-signal']").value("-60"))
            .andExpect(jsonPath("$.wireless.rows[0]['p-throughput']").value("10000.0"))
            .andExpect(jsonPath("$.wireless.rows[1]['connection-status']").value("disconnected"))
            .andExpect(jsonPath("$.wireless.rows[1]['avg-signal']").doesNotExist());
        verifyNoInteractions(provider);
        when(provider.read(host, "wireless", null)).thenReturn(new EquipmentProvider.Snapshot(50,
            List.of(Map.of("mac-address", "aa-bb-cc-dd-ee-01", "avg-signal", "-55"),
                Map.of("mac-address", "AA:BB:CC:DD:EE:04"),
                Map.of("mac-address", online, "connection-status", "disconnected", "avg-signal", "-90"),
                Map.of("mac-address", offline, "connection-status", "disconnected", "avg-signal", "-80"),
                Map.of("mac-address", "AA:BB:CC:DD:EE:03", "connection-status", "disconnected")), null));
        mvc.perform(get("/api/ap/42/panel/wireless"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.rows.length()").value(3))
            .andExpect(jsonPath("$.rows[0]['recorded-login']").value("one"))
            .andExpect(jsonPath("$.rows[0]['avg-signal']").value("-55"))
            .andExpect(jsonPath("$.rows[2]['mac-address']").value(offline))
            .andExpect(jsonPath("$.rows[2]['connection-status']").value("disconnected"))
            .andExpect(jsonPath("$.rows[2]['avg-signal']").doesNotExist());
        assertEquals(2, repository.all().getFirst().connectedClients());
        assertEquals(3, db.queryForObject("SELECT COUNT(*) FROM radio_collection", Integer.class));
        when(provider.read(host, "wireless", null)).thenReturn(new EquipmentProvider.Snapshot(60, List.of(), null));
        mvc.perform(get("/api/ap/42/panel/wireless"))
            .andExpect(jsonPath("$.rows.length()").value(2))
            .andExpect(jsonPath("$.rows[0]['connection-status']").value("disconnected"))
            .andExpect(jsonPath("$.rows[0]['avg-signal']").doesNotExist());
    }

    @Test void opensSavedPanelWithoutEquipmentOrInventoryAccess() throws Exception {
        service.define(List.of("42"));
        service.save("42", valid);
        when(provider.capabilities()).thenReturn(Set.of("overview", "interfaces", "wireless"));
        when(provider.read(host, "overview", null)).thenReturn(
            new EquipmentProvider.Snapshot(100, List.of(Map.of("board-name", "AP registrado")), null));
        when(provider.read(host, "interfaces", null)).thenReturn(
            new EquipmentProvider.Snapshot(101, List.of(Map.of("name", "ether1")), null));
        when(provider.read(host, "wireless", null)).thenReturn(
            new EquipmentProvider.Snapshot(102, List.of(Map.of("quality-severity", "2")), null));
        var ixc = mock(br.com.scriptping.ixc.IxcClient.class);
        when(ixc.findByMacs(anyCollection())).thenReturn(List.of());
        var assessment = new LatencyAssessmentService(service, ixc,
            mock(br.com.scriptping.ingestion.ClientPingSessions.class),
            mock(br.com.scriptping.ingestion.CollectorClient.class));
        assessment.prepare("42");
        service.read("42", "interfaces", null);
        clearInvocations(provider, inventory);
        mvc.perform(get("/api/ap/42/latest"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.overview.rows[0]['board-name']").value("AP registrado"))
            .andExpect(jsonPath("$.interfaces.rows[0].name").value("ether1"))
            .andExpect(jsonPath("$.wireless.measuredAt").value(102));
        verifyNoInteractions(provider, inventory);
    }

    @Test void importingRevalidatesLegacyDisabledCredentialsAutomatically() {
        hosts.configure("42", new br.com.scriptping.hosts.HostRepository.Credentials("MikroTik", "reader", secrets.encrypt("legacy-secret"),
            8728, false, "INACTIVE", "", null, false, null));
        service.define(List.of("42"));
        assertEquals("ACTIVE", service.configuration("42").status());
        assertEquals("legacy-secret", connections.require(host).password());
        verify(provider).testConnection(eq(host), eq(new EquipmentProvider.Connection("reader", "legacy-secret", 8728, false)));
    }

    @Test void importingUsesHostAuthenticationAndRevalidatesIt() {
        authentication.save("42", new br.com.scriptping.hosts.HostAuthentication.Input("MikroTik", "reader", "host-secret", 8728, true, false));
        clearInvocations(provider);
        service.define(List.of("42"));
        assertEquals("ACTIVE", service.configuration("42").status());
        verify(provider).testConnection(eq(host), eq(new EquipmentProvider.Connection("reader", "host-secret", 8728, false)));
        service.delete("42");
        assertNotNull(hosts.credentials("42"));
        doThrow(new ResponseStatusException(org.springframework.http.HttpStatus.BAD_GATEWAY, "denied")).when(provider).testConnection(any(), any());
        service.define(List.of("42"));
        assertEquals("CONNECTION_FAILED", service.configuration("42").status());
        assertThrows(ResponseStatusException.class, () -> service.read("42", "overview", null));
    }

    @Test void newRoutesRequireClassificationAndOldPageIsRemoved() throws Exception {
        mvc.perform(get("/ap/42")).andExpect(status().isNotFound());
        mvc.perform(post("/api/ap").contentType("application/json").content("{\"hostIds\":[\"42\"]}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].hostId").value("42"));
        mvc.perform(get("/ap/42")).andExpect(status().isOk()).andExpect(view().name("host"));
        mvc.perform(get("/hosts/42")).andExpect(status().isNotFound());
        mvc.perform(get("/api/ap")).andExpect(header().string("Cache-Control", "no-store"));
    }

    @Test void importsPendingAndBlocksCollectionWithoutContactingEquipment() {
        service.define(List.of("42"));
        assertEquals("PENDING", service.list().getFirst().status());
        assertNull(service.configuration("42").manufacturer());
        assertThrows(ResponseStatusException.class, () -> service.read("42", "overview", null));
        verify(provider, never()).read(any(), any(), any());
    }
    @Test void savingTestsExactCredentialsAndOnlyActivatesOnSuccess() {
        service.define(List.of("42"));
        var saved = service.save("42", valid);
        assertEquals("ACTIVE", saved.status());
        verify(provider).testConnection(eq(host), eq(new EquipmentProvider.Connection("reader", "private-secret", 8729)));
        assertNotEquals("private-secret", hosts.credentials("42").encryptedPassword());
        assertEquals("private-secret", secrets.decrypt(hosts.credentials("42").encryptedPassword()));
        doThrow(new ResponseStatusException(org.springframework.http.HttpStatus.BAD_GATEWAY, "Autenticação recusada."))
            .when(provider).testConnection(any(), any());
        saved = service.save("42", new AccessPointService.ConfigurationInput("MikroTik", "other", "wrong", 1234, true));
        assertEquals("CONNECTION_FAILED", saved.status());
        assertTrue(saved.enabled());
        assertEquals("other", saved.login());
        assertTrue(saved.message().contains("Falha na conexão"));
        assertTrue(saved.message().contains("Autenticação recusada."));
        assertThrows(ResponseStatusException.class, () -> service.read("42", "wireless", null));
    }
    @Test void testAloneDoesNotSaveOrActivateAndSavingRetests() {
        service.define(List.of("42"));
        assertTrue(service.test("42", valid).success());
        assertEquals("PENDING", service.configuration("42").status());
        assertFalse(service.configuration("42").passwordConfigured());
        service.save("42", valid);
        verify(provider, times(2)).testConnection(any(), any());
    }
    @Test void savingAlwaysValidatesAndBlankPasswordPreservesSavedSecret() {
        service.define(List.of("42"));
        service.save("42", valid);
        clearInvocations(provider);
        var saved = service.save("42", new AccessPointService.ConfigurationInput("MikroTik", "reader", "", 8729, false));
        assertEquals("ACTIVE", saved.status());
        assertEquals("private-secret", secrets.decrypt(hosts.credentials("42").encryptedPassword()));
        verify(provider).testConnection(any(), any());
        assertEquals("private-secret", connections.require(host).password());
    }
    @Test void equipmentCredentialsAreIsolatedAndIpChangeRequiresRevalidation() {
        var second = new Host("43", "Other AP", "192.0.2.43", List.of());
        local(second);
        when(inventory.hosts()).thenReturn(List.of(host, second));
        service.define(List.of("42", "43")); service.save("42", valid);
        service.save("43", new AccessPointService.ConfigurationInput("MikroTik", "other", "other-secret", 1234, true, true));
        var resolver = new br.com.scriptping.hosts.HostConnections(hosts, secrets);
        assertEquals("private-secret", resolver.require(host).password());
        assertEquals("other-secret", resolver.require(second).password());
        assertEquals(1234, resolver.require(second).port());
        assertTrue(resolver.require(second).tls());
        assertFalse(resolver.require(host).tls());
        var changed = new Host("42", "Renamed", "192.0.2.99", List.of());
        local(changed);
        when(inventory.hosts()).thenReturn(List.of(changed, second));
        assertThrows(ResponseStatusException.class, () -> resolver.require(changed));
        assertEquals("CONNECTION_FAILED", service.list().stream().filter(r -> r.hostId().equals("42")).findFirst().orElseThrow().status());
        assertEquals("reader", service.configuration("42").login());
    }
    @Test void validatesFieldsAndDeletesOnlyLocalApAllowingReimport() throws Exception {
        service.define(List.of("42"));
        assertThrows(ResponseStatusException.class, () -> service.save("42", new AccessPointService.ConfigurationInput("Ubiquiti", "a", "b", 8729, true)));
        assertThrows(ResponseStatusException.class, () -> service.save("42", new AccessPointService.ConfigurationInput("MikroTik", "a", "b", 65536, true)));
        assertThrows(ResponseStatusException.class, () -> service.save("42", new AccessPointService.ConfigurationInput("MikroTik", "a", "", 8729, true)));
        service.save("42", valid);
        mvc.perform(get("/api/ap/42/configuration")).andExpect(status().isOk())
            .andExpect(jsonPath("$.password").doesNotExist()).andExpect(jsonPath("$.encryptedPassword").doesNotExist())
            .andExpect(jsonPath("$.passwordConfigured").value(true));
        when(inventory.hosts()).thenReturn(List.of());
        mvc.perform(delete("/api/ap/42")).andExpect(status().isOk());
        assertTrue(repository.all().isEmpty());
        when(inventory.hosts()).thenReturn(List.of(host));
        assertEquals(List.of(host), service.candidates());
        verify(inventory, atLeastOnce()).hosts(); verifyNoMoreInteractions(inventory);
        service.define(List.of("42"));
        assertEquals("ACTIVE", service.configuration("42").status());
        assertTrue(service.configuration("42").passwordConfigured());
    }

    @Test void ubiquitiConfigurationUsesSshPortAndDiscardsTls() {
        var ubnt = mock(EquipmentProvider.class);
        when(ubnt.manufacturer()).thenReturn("Ubiquiti");
        when(ubnt.capabilities()).thenReturn(Set.of("overview", "wireless"));
        authentication = new br.com.scriptping.hosts.HostAuthentication(hosts, secrets, List.of(provider, ubnt));
        service = new AccessPointService(repository, inventory, List.of(provider, ubnt), authentication, connections, hosts);
        service.define(List.of("42"));
        var saved = service.save("42", new AccessPointService.ConfigurationInput("Ubiquiti", "reader", "secret", 2222, true, true));
        assertEquals("ACTIVE", saved.status());
        assertEquals("Ubiquiti", saved.manufacturer());
        assertEquals(2222, saved.port());
        assertFalse(saved.tls());
        verify(ubnt).testConnection(host, new EquipmentProvider.Connection("reader", "secret", 2222, false));
        when(ubnt.read(host, "wireless", null)).thenReturn(new EquipmentProvider.Snapshot(123,
            List.of(Map.of("mac-address", "AA", "connection-status", "disconnected")), ""));
        service.read("42", "wireless", null);
        assertEquals(0, repository.all().getFirst().connectedClients());
        verify(provider, never()).read(any(), any(), any());
    }

    @Test void configurationApiSavesAndTestsWithoutReturningPasswords() throws Exception {
        service.define(List.of("42"));
        String body = "{\"manufacturer\":\"MikroTik\",\"login\":\"reader\",\"password\":\"private-secret\",\"port\":8729,\"enabled\":true}";
        mvc.perform(post("/api/ap/42/configuration/test").contentType("application/json").content(body))
            .andExpect(status().isNotFound());
        mvc.perform(put("/api/ap/42/configuration").contentType("application/json").content(body))
            .andExpect(status().isMethodNotAllowed());
        service.save("42", valid);
        mvc.perform(get("/api/ap/42/configuration")).andExpect(status().isOk())
            .andExpect(jsonPath("$.password").doesNotExist()).andExpect(jsonPath("$.passwordConfigured").value(true));
        mvc.perform(get("/api/ap")).andExpect(status().isOk())
            .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private-secret"))));
    }
}
