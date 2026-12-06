package br.com.scriptping.fiber;

import br.com.scriptping.hosts.HostRepository;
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
        var inventory = new FiberInventory(jdbc, hosts, discovery, digistar, null,
            new TransactionTemplate(new DataSourceTransactionManager(data)));
        var first = List.of(
            new ScannedOnu("1/1/1", "7", null, null, null, null, null, null),
            new ScannedOnu("1/1/1", "8", null, null, null, null, null, null));
        var second = List.of(new ScannedOnu("1/1/1", "7", null, null, new BigDecimal("-19.43"), null, "DOWN", "DACMED8CF2E5"));
        when(discovery.discover("42")).thenReturn(
            new OltReading(first, 8, "DM4612", 1),
            new OltReading(second, 8, null, 1, List.of("1/1/1", "1/1/2")),
            new OltReading(List.of(), 8, null, 1))
            .thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.BAD_GATEWAY));

        assertThat(inventory.register(List.of("42", "42"))).isEqualTo(1);
        assertThat(inventory.register(List.of("42"))).isZero();
        assertThat(inventory.scan("42")).isEqualTo(new FiberInventory.ScanResult(2, 2, 0));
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
        assertThat(clients.getFirst().serialNumber()).isEqualTo("DACMED8CF2E5");
        assertThat(clients.getFirst().operationalState()).isEqualTo("DOWN");
        assertThat(clients.getFirst().signal()).isEqualByComparingTo("-19.43");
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
