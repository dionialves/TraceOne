package br.com.scriptping.fiber;

import br.com.scriptping.hosts.HostRepository;
import br.com.scriptping.ixc.IxcClient;
import br.com.scriptping.hosts.ManagedHost;
import br.com.scriptping.datacom.DatacomOnuDiscovery;
import br.com.scriptping.digistar.DigistarOnuDiscovery;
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
        when(ixc.findFiberLogins(identifiers)).thenReturn(java.util.Map.of("DACMED8CF2E5", "fibra-1"));
        when(ixc.findFiberLogins(java.util.Set.of("DACMED8CF2E5")))
            .thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.BAD_GATEWAY));
        var inventory = new FiberInventory(jdbc, hosts, discovery, digistar, null,
            new TransactionTemplate(new DataSourceTransactionManager(data)), ixc);
        var first = List.of(
            new ScannedOnu("1/1/1", "7", null, null, null, null, null, "DACMED8CF2E5"),
            new ScannedOnu("1/1/1", "8", null, "aa:bb:cc:dd:ee:02", null, null, null, null));
        var second = List.of(new ScannedOnu("1/1/1", "7", null, null, new BigDecimal("-19.43"), null, "DOWN", "DACMED8CF2E5"));
        when(discovery.discover("42")).thenReturn(
            new OltReading(first, 8, "DM4612", 1),
            new OltReading(second, 8, null, 1, List.of("1/1/1", "1/1/2")),
            new OltReading(List.of(), 8, null, 1))
            .thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.BAD_GATEWAY));

        assertThat(inventory.register(List.of("42", "42"))).isEqualTo(1);
        assertThat(inventory.register(List.of("42"))).isZero();
        assertThat(inventory.scan("42")).isEqualTo(new FiberInventory.ScanResult(2, 2, 0));
        var firstReadAt = inventory.clients().getLast().lastReadAt();
        assertThat(firstReadAt).isNotNull();
        assertThat(inventory.scan("42")).isEqualTo(new FiberInventory.ScanResult(1, 0, 1));
        var summary = inventory.olts().getFirst();
        assertThat(summary.model()).isEqualTo("DM4612");
        assertThat(summary.ponCount()).isEqualTo(8);
        assertThat(summary.onus()).isEqualTo(1);
        assertThat(summary.online()).isZero();
        assertThat(summary.offline()).isEqualTo(1);
        assertThat(summary.activePons()).isEqualTo(1);
        var clients = inventory.clients();
        assertThat(clients).extracting(FiberInventory.Onu::present).containsExactly(true, false);
        assertThat(clients.getFirst().lastReadAt()).isGreaterThanOrEqualTo(firstReadAt);
        assertThat(clients.getLast().lastReadAt()).isEqualTo(firstReadAt);
        verify(ixc).findFiberLogins(identifiers);
        assertThat(clients.getFirst().erpLogin()).isEqualTo("fibra-1");
        assertThat(clients.getLast().erpLogin()).isNull();
        assertThat(clients.getFirst().serialNumber()).isEqualTo("DACMED8CF2E5");
        assertThat(clients.getFirst().operationalState()).isEqualTo("DOWN");
        assertThat(clients.getFirst().signal()).isEqualByComparingTo("-19.43");
        var history = inventory.clientDetails("42", clients.getFirst().index(), 1);
        assertThat(history.total()).isEqualTo(2);
        assertThat(history.history().getFirst().signal()).isEqualByComparingTo("-19.43");
        assertThat(history.history().getLast().signal()).isNull();
        assertThat(inventory.clientDetails("42", clients.getLast().index(), 1).total()).isEqualTo(1);
        var snapshot = inventory.oltOnus("42");
        assertThat(snapshot.counts()).isEqualTo(new FiberInventory.OnuCounts(1, 0, 1));
        assertThat(snapshot.ports()).containsExactly(
            new FiberInventory.PonCounts("1/1/1", new FiberInventory.OnuCounts(1, 0, 1)),
            new FiberInventory.PonCounts("1/1/2", new FiberInventory.OnuCounts(0, 0, 0)));
        assertThat(inventory.oltOnus("42")).isEqualTo(snapshot);
        verify(discovery, times(2)).discover("42");
        assertThat(inventory.scan("42")).isEqualTo(new FiberInventory.ScanResult(0, 0, 0));
        assertThat(inventory.olts().getFirst().onus()).isZero();
        assertThat(inventory.olts().getFirst().activePons()).isEqualTo(1);
        var lastScan = inventory.olt("42").lastScan();
        assertThatThrownBy(() -> inventory.scan("42")).isInstanceOf(ResponseStatusException.class);
        assertThat(inventory.clients()).noneMatch(FiberInventory.Onu::present);
        assertThat(inventory.olt("42").lastScan()).isEqualTo(lastScan);
        assertThat(inventory.clientDetails("42", clients.getFirst().index(), 1).total()).isEqualTo(2);

        jdbc.update("UPDATE fiber_onu SET serial_number = ? WHERE host_id = ? AND onu_index = ?",
            "DACMED8CF2E6", "42", clients.getFirst().index());
        assertThat(inventory.clientDetails("42", clients.getFirst().index(), 1).history()).isEmpty();
        assertThat(inventory.deleteOnus(List.of("42/" + clients.getFirst().index()))).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fiber_onu_history", Integer.class)).isEqualTo(1);

        when(credentials.manufacturer()).thenReturn("Digistar");
        var digistarOnu = new ScannedOnu("2", "7", "Cliente", null, new BigDecimal("-22.5"), null, "UP", "DGST21400004");
        when(digistar.discover("42", credentials)).thenReturn(new OltReading(List.of(digistarOnu), 2, "DOLT 1048", 1, List.of("1", "2")))
            .thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.BAD_GATEWAY));
        assertThat(inventory.scan("42")).isEqualTo(new FiberInventory.ScanResult(1, 1, 0));
        assertThat(inventory.oltOnus("42").counts()).isEqualTo(new FiberInventory.OnuCounts(1, 1, 0));
        assertThat(inventory.olts().getFirst().model()).isEqualTo("DOLT 1048");
        assertThatThrownBy(() -> inventory.scan("42")).isInstanceOf(ResponseStatusException.class);
        assertThat(inventory.oltOnus("42").counts()).isEqualTo(new FiberInventory.OnuCounts(1, 1, 0));
    }
}
