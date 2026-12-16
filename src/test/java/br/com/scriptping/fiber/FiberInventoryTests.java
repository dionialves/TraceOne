package br.com.scriptping.fiber;

import br.com.scriptping.hosts.HostRepository;
import br.com.scriptping.ixc.IxcClient;
import br.com.scriptping.hosts.ManagedHost;
import br.com.scriptping.datacom.DatacomOnuDiscovery;
import br.com.scriptping.digistar.DigistarOnuDiscovery;
import br.com.scriptping.vsolution.VsolutionOnuDiscovery;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class FiberInventoryTests {
    @Test void savesTheAssignedPositionVlanAndPortsAfterAuthorization() throws Exception {
        var data = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(data);
        var jdbc = new JdbcTemplate(data);
        jdbc.update("INSERT INTO app_host(host_id, payload, synced_at) VALUES ('42', '{}', 0), ('43', '{}', 0)");
        jdbc.update("INSERT INTO fiber_olt(host_id) VALUES ('42'), ('43')");
        jdbc.update("""
            INSERT INTO fiber_onu(host_id, onu_index, present, vlan, gem_port, service_port)
            VALUES ('42', '1/1/1:5', TRUE, '101', NULL, '23'), ('43', '1:5', TRUE, '101', '501', NULL)
            """);
        var hosts = mock(HostRepository.class);
        var datacomCredentials = mock(HostRepository.Credentials.class);
        var digistarCredentials = mock(HostRepository.Credentials.class);
        when(hosts.credentials("42")).thenReturn(datacomCredentials);
        when(hosts.credentials("43")).thenReturn(digistarCredentials);
        when(datacomCredentials.manufacturer()).thenReturn("Datacom");
        when(digistarCredentials.manufacturer()).thenReturn("Digistar");
        var datacom = mock(DatacomOnuDiscovery.class);
        var digistar = mock(DigistarOnuDiscovery.class);
        java.util.function.Consumer<String> progress = message -> {};
        when(datacom.authorizeOnu("42", datacomCredentials, "1/1/2", null, "cliente.1", "DACMED65DF32", 259, null, progress))
            .thenReturn(new DatacomOnuDiscovery.Authorization(39, "108"));
        when(digistar.authorizeOnu("43", digistarCredentials, "2", null, "DGST21520D3B", null, 333, progress))
            .thenReturn(new DigistarOnuDiscovery.Authorization(17, "502", true));
        var inventory = new FiberInventory(jdbc, hosts, datacom, digistar, null,
            new TransactionTemplate(new DataSourceTransactionManager(data)), mock(IxcClient.class));
        long datacomId = jdbc.queryForObject("SELECT id FROM fiber_onu WHERE host_id = '42'", Long.class);
        long digistarId = jdbc.queryForObject("SELECT id FROM fiber_onu WHERE host_id = '43'", Long.class);

        inventory.authorizeOnu(datacomId, "cliente.1", null, "DACMED65DF32", "1/1/2", 259, null, null, progress, () -> {});
        inventory.authorizeOnu(digistarId, null, null, "DGST21520D3B", "2", 333, null, null, progress, () -> {});

        assertThat(jdbc.queryForList("SELECT onu_index, pon, vlan, service_port FROM fiber_onu WHERE id = ?", datacomId))
            .containsExactly(java.util.Map.of("ONU_INDEX", "1/1/2:39", "PON", "1/1/2", "VLAN", "259", "SERVICE_PORT", "108"));
        assertThat(jdbc.queryForList("SELECT onu_index, pon, vlan, gem_port FROM fiber_onu WHERE id = ?", digistarId))
            .containsExactly(java.util.Map.of("ONU_INDEX", "2:17", "PON", "2", "VLAN", "333", "GEM_PORT", "502"));
    }

    @Test void deletesOnlyOltsWithoutAnyLinkedOnu() {
        var data = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(data);
        var jdbc = new JdbcTemplate(data);
        jdbc.update("INSERT INTO app_host(host_id, payload, synced_at) VALUES ('42', '{}', 0)");
        jdbc.update("INSERT INTO fiber_olt(host_id) VALUES ('42')");
        jdbc.update("INSERT INTO fiber_onu(host_id, onu_index, present) VALUES ('42', '1', TRUE)");
        var inventory = new FiberInventory(jdbc, mock(HostRepository.class), null, null, null,
            new TransactionTemplate(new DataSourceTransactionManager(data)), mock(IxcClient.class));

        assertThatThrownBy(() -> inventory.delete("42")).hasMessageContaining("ONUs vinculadas");
        jdbc.update("UPDATE fiber_onu SET present = FALSE WHERE host_id = '42'");
        assertThatThrownBy(() -> inventory.delete("42")).hasMessageContaining("ONUs vinculadas");
        assertThat(inventory.clients()).hasSize(1);

        jdbc.update("INSERT INTO app_host(host_id, payload, synced_at) VALUES ('43', '{}', 0)");
        jdbc.update("INSERT INTO fiber_olt(host_id) VALUES ('43')");
        jdbc.update("INSERT INTO fiber_onu(host_id, onu_index, present) VALUES ('43', '1', TRUE)");
        assertThat(inventory.deleteOnus(List.of("42/1"))).isEqualTo(1);
        assertThat(inventory.clients()).extracting(FiberInventory.Onu::hostId).containsExactly("43");
        inventory.delete("42");
        assertThat(jdbc.queryForList("SELECT host_id FROM fiber_olt", String.class)).containsExactly("43");
        assertThat(jdbc.queryForList("SELECT host_id FROM app_host", String.class)).containsExactlyInAnyOrder("42", "43");
    }

    @Test void preservesLegacyMacDuplicatesAndTheirPositionHistory() {
        var data = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        var schema = new ResourceDatabasePopulator(new ClassPathResource("schema.sql"));
        schema.execute(data);
        var jdbc = new JdbcTemplate(data);
        jdbc.execute("DROP TABLE fiber_onu_history");
        jdbc.execute("DROP TABLE fiber_onu");
        jdbc.execute("""
            CREATE TABLE fiber_onu (
                host_id VARCHAR(255), onu_index VARCHAR(255), mac TEXT, present BOOLEAN, last_read_at BIGINT,
                CONSTRAINT fiber_onu_pkey PRIMARY KEY(host_id, onu_index)
            )
            """);
        jdbc.execute("""
            CREATE TABLE fiber_onu_history (
                id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, host_id VARCHAR(255), onu_index VARCHAR(255),
                mac TEXT, serial_number VARCHAR(64), collected_at BIGINT,
                CONSTRAINT fiber_onu_history_host_id_onu_index_fkey
                    FOREIGN KEY(host_id, onu_index) REFERENCES fiber_onu(host_id, onu_index) ON DELETE CASCADE
            )
            """);
        jdbc.update("INSERT INTO fiber_onu VALUES ('42', '1:7', 'aa:bb:cc:dd:ee:ff', FALSE, 1)");
        jdbc.update("INSERT INTO fiber_onu VALUES ('42', '2:8', 'AABBCCDDEEFF', TRUE, 2)");
        jdbc.update("""
            INSERT INTO fiber_onu_history(host_id, onu_index, mac, collected_at)
            VALUES ('42', '1:7', 'AABBCCDDEEFF', 1), ('42', '2:8', 'AABBCCDDEEFF', 2)
            """);

        schema.execute(data);
        schema.execute(data);
        assertThat(jdbc.queryForList("SELECT onu_index FROM fiber_onu ORDER BY onu_index", String.class))
            .containsExactly("1:7", "2:8");
        assertThat(jdbc.queryForList("""
            SELECT o.onu_index FROM fiber_onu_history h JOIN fiber_onu o ON o.id = h.onu_id
            ORDER BY h.collected_at
            """, String.class)).containsExactly("1:7", "2:8");
        assertThat(jdbc.queryForList("SELECT onu_index FROM fiber_onu_history ORDER BY collected_at", String.class))
            .containsExactly("1:7", "2:8");
    }

    @Test void rescansWithoutDuplicatesAndSupportsAnOltWithOnlyAnActiveTransceiver() throws Exception {
        var data = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(data);
        var jdbc = new JdbcTemplate(data);
        jdbc.update("INSERT INTO app_host(host_id, payload, synced_at) VALUES ('42', '{}', 0)");
        var hosts = mock(HostRepository.class);
        var discovery = mock(DatacomOnuDiscovery.class);
        var host = mock(ManagedHost.class);
        when(host.id()).thenReturn("42");
        when(host.hostname()).thenReturn("OLT");
        when(hosts.all()).thenReturn(List.of(host));
        when(hosts.require("42")).thenReturn(host);
        var credentials = mock(HostRepository.Credentials.class);
        when(credentials.manufacturer()).thenReturn("Datacom");
        when(hosts.credentials("42")).thenReturn(credentials);
        var digistar = mock(DigistarOnuDiscovery.class);
        var ixc = mock(IxcClient.class);
        when(ixc.configured()).thenReturn(true);
        var identifiers = java.util.Set.of("DACMED8CF2E5", "AA:BB:CC:DD:EE:02");
        when(ixc.findFiberLogins(identifiers)).thenReturn(new IxcClient.FiberLogins(
            java.util.Map.of("DACMED8CF2E5", "fibra-1"), java.util.Set.of("fibra-1")));
        when(ixc.findFiberLogins(java.util.Set.of("DACMED8CF2E5")))
            .thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.BAD_GATEWAY));
        var inventory = new FiberInventory(jdbc, hosts, discovery, digistar, null,
            new TransactionTemplate(new DataSourceTransactionManager(data)), ixc);
        var first = List.of(
            new ScannedOnu("1/1/1", "7", null, null, null, null, "UP", "DACMED8CF2E5", null, "108"),
            new ScannedOnu("1/1/1", "8", null, "aa:bb:cc:dd:ee:02", null, null, "DOWN", null));
        var second = List.of(new ScannedOnu("1/1/2", "9", null, null, new BigDecimal("-19.43"), null, "DOWN", "DACMED8CF2E5", null, "109"));
        when(discovery.discover("42")).thenReturn(
            new OltReading(first, 2, "DM4612", 1, List.of("1/1/1", "1/1/2")),
            new OltReading(List.of(), 1, null, 0, List.of("1/1/1")),
            new OltReading(List.of(), 2, null, 1, List.of("1/1/1", "1/1/2")))
            .thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.BAD_GATEWAY));

        assertThat(inventory.register(List.of("42", "42"))).isEqualTo(1);
        assertThat(inventory.register(List.of("42"))).isZero();
        assertThat(inventory.scan("42")).isEqualTo(new FiberInventory.ScanResult(2, 2, 0));
        assertThat(inventory.clients().getFirst().servicePort()).isEqualTo("108");
        var originalOnu = inventory.clients().getFirst();
        var removedId = inventory.clients().getLast().id();
        var firstReadAt = originalOnu.lastReadAt();
        assertThat(firstReadAt).isNotNull();
        when(discovery.discover(eq("42"), any())).thenAnswer(call -> {
            java.util.function.Consumer<String> onCommand = call.getArgument(1);
            onCommand.accept("# show running-config interface gpon 1/1/1 | nomore");
            onCommand.accept("# show running-config interface gpon 1/1/2 | nomore");
            onCommand.accept("# show interface gpon 1/1/2 onu 9");
            return new OltReading(second, 2, null, 1, List.of("1/1/1", "1/1/2"));
        });
        var logs = new java.util.ArrayList<String>();
        assertThatThrownBy(() -> inventory.scan("42", step -> logs.add(step.message()), () -> {}, () -> {
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fiber_onu_history", Long.class)).isEqualTo(2);
            throw new java.util.concurrent.CancellationException();
        })).isInstanceOf(java.util.concurrent.CancellationException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fiber_onu_history", Long.class)).isEqualTo(2);
        assertThat(inventory.clients()).allMatch(FiberInventory.Onu::present).hasSize(2);
        assertThat(inventory.olt("42").lastScan()).isEqualTo(firstReadAt);
        assertThat(logs.stream().filter("Avaliando configurações das interfaces GPON."::equals).count()).isEqualTo(1);
        assertThat(logs).contains("Consultando informações individuais das ONUs.",
            "Gravando dados da OLT, posições das ONUs e histórico.");
        assertThat(inventory.scan("42", step -> logs.add(step.message()), () -> {}, () -> {}))
            .isEqualTo(new FiberInventory.ScanResult(1, 0, 1));
        var summary = inventory.olts().getFirst();
        assertThat(summary.model()).isEqualTo("DM4612");
        assertThat(summary.ponCount()).isEqualTo(2);
        assertThat(summary.onus()).isEqualTo(1);
        assertThat(summary.online()).isZero();
        assertThat(summary.offline()).isEqualTo(1);
        assertThat(summary.activePons()).isEqualTo(1);
        var clients = inventory.clients();
        assertThat(clients).extracting(FiberInventory.Onu::id).containsExactly(originalOnu.id());
        assertThat(clients.getFirst().lastReadAt()).isGreaterThanOrEqualTo(firstReadAt);
        verify(ixc).findFiberLogins(identifiers);
        assertThat(clients.getFirst().erpLogin()).isEqualTo("fibra-1");
        assertThatThrownBy(() -> inventory.clientDetails(removedId, 1)).isInstanceOf(ResponseStatusException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fiber_onu_history WHERE onu_id = ?", Integer.class, removedId))
            .isZero();
        assertThat(clients.getFirst().serialNumber()).isEqualTo("DACMED8CF2E5");
        assertThat(clients.getFirst().operationalState()).isEqualTo("DOWN");
        assertThat(clients.getFirst().servicePort()).isEqualTo("109");
        assertThat(clients.getFirst().signal()).isEqualByComparingTo("-19.43");
        var history = inventory.clientDetails("42", clients.getFirst().index(), 1);
        assertThat(history.total()).isEqualTo(2);
        assertThat(history.history()).extracting(FiberInventory.OnuCollection::pon).containsExactly("1/1/2", "1/1/1");
        assertThat(history.history().getFirst().signal()).isEqualByComparingTo("-19.43");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(data);
        assertThat(inventory.clientDetails(originalOnu.id(), 1).total()).isEqualTo(2);
        var snapshot = inventory.oltOnus("42");
        assertThat(snapshot.counts()).isEqualTo(new FiberInventory.OnuCounts(1, 0, 1));
        assertThat(snapshot.ports()).containsExactly(
            new FiberInventory.PonCounts("1/1/1", new FiberInventory.OnuCounts(0, 0, 0)),
            new FiberInventory.PonCounts("1/1/2", new FiberInventory.OnuCounts(1, 0, 1)));
        assertThat(inventory.oltOnus("42")).isEqualTo(snapshot);
        verify(discovery).discover("42");
        assertThatThrownBy(() -> inventory.scan("42")).isInstanceOf(ResponseStatusException.class);
        assertThat(inventory.clientDetails(originalOnu.id(), 1).total()).isEqualTo(2);
        assertThat(inventory.scan("42")).isEqualTo(new FiberInventory.ScanResult(0, 0, 0));
        assertThat(inventory.olts().getFirst().onus()).isZero();
        assertThat(inventory.olts().getFirst().activePons()).isEqualTo(1);
        var lastScan = inventory.olt("42").lastScan();
        assertThatThrownBy(() -> inventory.scan("42")).isInstanceOf(ResponseStatusException.class);
        assertThat(inventory.clients()).isEmpty();
        assertThat(inventory.olt("42").lastScan()).isEqualTo(lastScan);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fiber_onu_history", Integer.class)).isZero();

        inventory.delete("42");
        inventory.register(List.of("42"));
        when(credentials.manufacturer()).thenReturn("Digistar");
        var digistarOnu = new ScannedOnu("2", "7", "Cliente", null, new BigDecimal("-22.5"), null, "UP", "DGST21400004", "501", null);
        when(digistar.discover("42", credentials)).thenReturn(new OltReading(List.of(digistarOnu), 2, "DOLT 1048", 1, List.of("1", "2")))
            .thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.BAD_GATEWAY));
        assertThat(inventory.scan("42")).isEqualTo(new FiberInventory.ScanResult(1, 1, 0));
        assertThat(inventory.oltOnus("42").counts()).isEqualTo(new FiberInventory.OnuCounts(1, 1, 0));
        assertThat(inventory.olts().getFirst().model()).isEqualTo("DOLT 1048");
        assertThat(inventory.clients().stream().filter(FiberInventory.Onu::present).findFirst())
            .hasValueSatisfying(onu -> assertThat(onu.gemPort()).isEqualTo("501"));
        assertThatThrownBy(() -> inventory.scan("42")).isInstanceOf(ResponseStatusException.class);
        assertThat(inventory.oltOnus("42").counts()).isEqualTo(new FiberInventory.OnuCounts(1, 1, 0));

        var moved = new ScannedOnu("2", "9", "nova descrição", "AABBCCDDEE02", new BigDecimal("-27"), "300", "UP", null);
        var replacement = new ScannedOnu("1/1/1", "8", "outra ONU", "aa:bb:cc:dd:ee:03", null, null, "UP", null);
        when(credentials.manufacturer()).thenReturn("Datacom");
        doReturn(new OltReading(List.of(moved, replacement), 3, null, 2, List.of("1/1/1", "1", "2"))).when(discovery).discover("42");
        assertThat(inventory.scan("42")).isEqualTo(new FiberInventory.ScanResult(2, 2, 0));
        var movedDetails = inventory.clientDetails("42", "2:9", 1);
        assertThat(movedDetails.onu().index()).isEqualTo("2:9");
        assertThat(movedDetails.onu().description()).isEqualTo("nova descrição");
        assertThat(movedDetails.onu().vlan()).isEqualTo("300");
        assertThat(movedDetails.history()).extracting(FiberInventory.OnuCollection::pon).containsExactly("2");
        assertThat(inventory.clientDetails("42", "1/1/1:8", 1).history()).hasSize(1);

        long originalId = movedDetails.onu().id();
        var scanIdentifiers = java.util.Set.of("AA:BB:CC:DD:EE:02", "AA:BB:CC:DD:EE:03");
        var automatic = new IxcClient.FiberLogins(
            java.util.Map.of("AA:BB:CC:DD:EE:02", "automatico"), java.util.Set.of("automatico"));
        var replacementLogin = new IxcClient.FiberLogins(
            java.util.Map.of("AA:BB:CC:DD:EE:02", "automatico-2"), java.util.Set.of("automatico-2"));
        var bothActive = new IxcClient.FiberLogins(replacementLogin.byIdentifier(),
            java.util.Set.of("automatico", "automatico-2"));
        var noActiveLogins = new IxcClient.FiberLogins(java.util.Map.of(), java.util.Set.of());
        when(ixc.findFiberLogins(scanIdentifiers)).thenReturn(automatic, bothActive, replacementLogin, noActiveLogins);
        inventory.scan("42");
        assertThat(inventory.clientDetails(originalId, 1).onu().erpLogin()).isEqualTo("automatico");
        assertThat(inventory.clientDetails(originalId, 1).total()).isEqualTo(2);
        inventory.scan("42");
        assertThat(inventory.clientDetails(originalId, 1).onu().erpLogin()).isEqualTo("automatico");
        inventory.scan("42");
        var newClient = inventory.clientDetails("42", "2:9", 1);
        long onuId = newClient.onu().id();
        assertThat(onuId).isNotEqualTo(originalId);
        assertThat(newClient.onu().erpLogin()).isEqualTo("automatico-2");
        assertThat(newClient.total()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fiber_onu_history WHERE onu_id = ?", Integer.class, originalId))
            .isZero();
        inventory.scan("42");
        var unlinked = inventory.clientDetails(onuId, 1).onu();
        assertThat(unlinked.erpLogin()).isNull();
        assertThat(unlinked.loginOrMac(true)).isEqualTo(unlinked.mac());

        long secondOnuId = inventory.clientDetails("42", "1/1/1:8", 1).onu().id();
        jdbc.update("UPDATE fiber_onu SET erp_login = ?, erp_login_manual = TRUE WHERE id IN (?, ?)",
            "manual", onuId, secondOnuId);
        var manualActive = new IxcClient.FiberLogins(
            replacementLogin.byIdentifier(), java.util.Set.of("manual", "automatico-2"));
        when(ixc.findFiberLogins(scanIdentifiers)).thenReturn(manualActive, noActiveLogins);
        inventory.scan("42");
        assertThat(inventory.clients()).extracting(FiberInventory.Onu::erpLogin).containsExactly("manual", "manual");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fiber_onu WHERE erp_login_manual = TRUE", Integer.class))
            .isEqualTo(2);
        inventory.scan("42");
        assertThat(inventory.clientDetails(secondOnuId, 1).onu().erpLogin()).isNull();
        assertThat(inventory.clientDetails(onuId, 1).onu().erpLogin()).isNull();
        assertThat(jdbc.queryForObject("SELECT erp_login_manual FROM fiber_onu WHERE id = ?", Boolean.class, onuId))
            .isFalse();

        var samePon = new ScannedOnu("2", "10", null, "aa:bb:cc:dd:ee:02", null, null, "DOWN", null);
        var ports = List.of("1/1/1", "1", "2");
        var duplicateMacReading = new OltReading(List.of(samePon, moved, replacement), 3, null, 2, ports);
        doReturn(duplicateMacReading, duplicateMacReading, new OltReading(List.of(moved, replacement), 3, null, 2, ports))
            .when(discovery).discover("42");
        assertThat(inventory.scan("42")).isEqualTo(new FiberInventory.ScanResult(3, 1, 2));
        var duplicate = inventory.clientDetails("42", "2:10", 1).onu();
        assertThat(duplicate.id()).isNotEqualTo(onuId);
        assertThat(duplicate.operationalState()).isEqualTo("DOWN");
        assertThat(inventory.scan("42")).isEqualTo(new FiberInventory.ScanResult(3, 0, 3));
        assertThat(inventory.clientDetails(duplicate.id(), 1).total()).isEqualTo(2);
        assertThat(inventory.clientDetails(onuId, 1).onu().index()).isEqualTo("2:9");
        assertThat(inventory.scan("42")).isEqualTo(new FiberInventory.ScanResult(2, 0, 2));
        assertThat(inventory.clientDetails(onuId, 1).onu().index()).isEqualTo("2:9");
        assertThatThrownBy(() -> inventory.clientDetails(duplicate.id(), 1)).isInstanceOf(ResponseStatusException.class);
        jdbc.update("INSERT INTO app_host(host_id, payload, synced_at) VALUES ('43', '{}', 0)");
        jdbc.update("INSERT INTO fiber_olt(host_id) VALUES ('43')");
        var otherHost = mock(ManagedHost.class);
        when(hosts.require("43")).thenReturn(otherHost);
        when(hosts.credentials("43")).thenReturn(credentials);
        when(discovery.discover("43")).thenReturn(new OltReading(List.of(samePon), 1, null, 1));
        assertThat(inventory.scan("43")).isEqualTo(new FiberInventory.ScanResult(1, 1, 0));
        assertThat(inventory.clients().stream().filter(FiberInventory.Onu::present)).hasSize(3);

        jdbc.update("UPDATE fiber_onu SET erp_login = ? WHERE id = ?", "login.atual", onuId);
        inventory.changeProvisioning(onuId, true, ignored -> {});
        verify(discovery).changeOnu(eq("42"), eq(credentials), eq("2"), eq("9"),
            isNull(), eq("AABBCCDDEE02"), eq("login.atual"), any());
        assertThat(inventory.clientDetails(onuId, 1).onu().description()).isEqualTo("login.atual");
        inventory.changeProvisioning(onuId, false, ignored -> {});
        assertThat(inventory.clientDetails(onuId, 1).onu().present()).isTrue();
        assertThat(inventory.clientDetails(onuId, 1).history()).isNotEmpty();
        assertThat(inventory.clientDetails("43", "2:10", 1).onu().present()).isTrue();

        var otherClient = inventory.clientDetails("42", "1/1/1:8", 1).onu();
        var swapped = List.of(
            new ScannedOnu("1/1/1", "8", null, moved.mac(), null, null, "DOWN", null),
            new ScannedOnu("2", "9", null, replacement.mac(), null, null, "UP", null));
        var incomplete = List.of(new ScannedOnu("1/1/1", "8", null, moved.mac(), null, null, null, null));
        doReturn(new OltReading(incomplete, 3, null, 1, ports), new OltReading(swapped, 3, null, 2, ports))
            .when(discovery).discover("42");
        assertThatThrownBy(() -> inventory.scan("42")).isInstanceOf(ResponseStatusException.class);
        assertThat(inventory.clientDetails(onuId, 1).onu().index()).isEqualTo("2:9");
        assertThat(inventory.scan("42")).isEqualTo(new FiberInventory.ScanResult(2, 0, 2));
        assertThat(inventory.clientDetails(onuId, 1).onu().index()).isEqualTo("1/1/1:8");
        assertThat(inventory.clientDetails(otherClient.id(), 1).onu().index()).isEqualTo("2:9");
    }

    @Test void adjustsOnlyEligibleOnusInOrderAndContinuesToTheNextOltAfterConnectionFailure() throws Exception {
        var data = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(data);
        var jdbc = new JdbcTemplate(data);
        jdbc.update("INSERT INTO app_host(host_id, payload, synced_at) VALUES ('42', '{}', 0), ('43', '{}', 0)");
        jdbc.update("INSERT INTO fiber_olt(host_id) VALUES ('42'), ('43')");
        jdbc.update("""
            INSERT INTO fiber_onu(host_id, onu_index, pon, serial_number, erp_login, description, present) VALUES
                ('42', '1/1/1:1', '1/1/1', 'DACMED000001', 'first', 'old', TRUE),
                ('42', '1/1/1:2', '1/1/1', 'DACMED000002', 'second', 'old', TRUE),
                ('43', '1/1/2:12', '1/1/2', 'DACMED000012', 'twelfth', 'old', TRUE),
                ('43', '1/1/2:7', '1/1/2', 'DACMED000007', 'seventh', 'old', TRUE),
                ('43', '1/1/13:1', '1/1/13', 'DACMED000013', 'same', 'same', TRUE)
            """);
        var hosts = mock(HostRepository.class);
        var first = mock(ManagedHost.class);
        var second = mock(ManagedHost.class);
        when(first.visibleName()).thenReturn("OLT A");
        when(second.visibleName()).thenReturn("OLT B");
        when(hosts.require("42")).thenReturn(first);
        when(hosts.require("43")).thenReturn(second);
        var credentials = mock(HostRepository.Credentials.class);
        when(credentials.manufacturer()).thenReturn("Datacom");
        when(hosts.credentials(anyString())).thenReturn(credentials);
        var datacom = mock(DatacomOnuDiscovery.class);
        doThrow(new java.io.IOException("Falha de conexão."))
            .when(datacom).changeDescriptions(eq("42"), eq(credentials), anyList(), any(), any());
        var changed = new java.util.ArrayList<String>();
        doAnswer(call -> {
            var changes = call.<List<DatacomOnuDiscovery.DescriptionChange>>getArgument(2);
            var result = call.<java.util.function.BiConsumer<Long, String>>getArgument(4);
            for (var change : changes) {
                changed.add(change.number() + ":" + change.description());
                result.accept(change.id(), "7".equals(change.number()) ? "ONU com outro identificador." : null);
            }
            return null;
        }).when(datacom).changeDescriptions(eq("43"), eq(credentials), anyList(), any(), any());
        var inventory = new FiberInventory(jdbc, hosts, datacom, null, null, null, mock(IxcClient.class));
        var ids = jdbc.queryForList("SELECT id FROM fiber_onu ORDER BY id DESC", Long.class);
        var preview = inventory.previewDescriptions(ids);
        assertThat(preview).extracting(FiberInventory.DescriptionPreview::position)
            .containsExactly("1/1/1 - 1", "1/1/1 - 2", "1/1/2 - 7", "1/1/2 - 12", "1/1/13 - 1");
        assertThat(preview.getLast().reason()).isEqualTo("Descrição já corresponde ao login.");

        var events = new java.util.ArrayList<FiberInventory.DescriptionEvent>();
        inventory.adjustDescriptions(preview.stream().filter(row -> row.reason() == null).toList(), events::add);

        assertThat(changed).containsExactly("7:seventh", "12:twelfth");
        verify(datacom).changeDescriptions(eq("43"), eq(credentials), anyList(), any(), any());
        var results = events.stream().filter(event -> event.processed() != null).toList();
        assertThat(results).extracting(FiberInventory.DescriptionEvent::processed).containsExactly(1, 2, 3, 4);
        assertThat(results).extracting(FiberInventory.DescriptionEvent::state).containsExactly("error", "error", "error", "success");
        assertThat(events.getLast().message()).isEqualTo("1 sucesso(s) · 3 falha(s).");
        assertThat(jdbc.queryForList("SELECT description FROM fiber_onu ORDER BY id", String.class))
            .containsExactly("old", "old", "twelfth", "old", "same");
    }

    @Test void truncatesVsolutionDescriptionForIndividualAndBatchUpdates() throws Exception {
        var data = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(data);
        var jdbc = new JdbcTemplate(data);
        jdbc.update("INSERT INTO app_host(host_id, payload, synced_at) VALUES ('42', '{}', 0)");
        jdbc.update("INSERT INTO fiber_olt(host_id) VALUES ('42')");
        jdbc.update("""
            INSERT INTO fiber_onu(host_id, onu_index, pon, mac, erp_login, description, present) VALUES
                ('42', '0/1:1', '0/1', '00:00:00:00:00:01', 'joao.ferreira.9939', 'old', TRUE),
                ('42', '0/1:2', '0/1', '00:00:00:00:00:02', 'joao.ferreira.9939', 'old', TRUE)
            """);
        var hosts = mock(HostRepository.class);
        var host = mock(ManagedHost.class);
        when(host.visibleName()).thenReturn("OLT EPON");
        when(hosts.require("42")).thenReturn(host);
        var credentials = mock(HostRepository.Credentials.class);
        when(credentials.manufacturer()).thenReturn("V-Solution");
        when(hosts.credentials("42")).thenReturn(credentials);
        var vsolution = mock(VsolutionOnuDiscovery.class);
        var session = mock(OnuChangeSession.class);
        doAnswer(call -> {
            call.<OnuChangeSession.Work>getArgument(3).run(session);
            return null;
        }).when(vsolution).withOnuChangeSession(eq("42"), eq(credentials), any(), any());
        var inventory = new FiberInventory(jdbc, hosts, null, null, vsolution, null, mock(IxcClient.class));
        var ids = jdbc.queryForList("SELECT id FROM fiber_onu ORDER BY id", Long.class);

        inventory.changeProvisioning(ids.getFirst(), true, ignored -> {});
        verify(vsolution).changeOnu(eq("42"), eq(credentials), eq("0/1"), eq("1"), isNull(),
            eq("00:00:00:00:00:01"), eq("joao.ferreira.99"), any());

        var preview = inventory.previewDescriptions(ids);
        assertThat(preview.getFirst().reason()).isEqualTo("Descrição já corresponde ao login.");
        assertThat(preview.getLast().reason()).isNull();
        assertThat(preview.getLast().description()).isEqualTo("joao.ferreira.99");
        inventory.adjustDescriptions(List.of(preview.getLast()), ignored -> {});
        verify(session).change("0/1", "2", null, "00:00:00:00:00:02", "joao.ferreira.99");
        assertThat(jdbc.queryForList("SELECT description FROM fiber_onu ORDER BY id", String.class))
            .containsExactly("joao.ferreira.99", "joao.ferreira.99");
    }

}
