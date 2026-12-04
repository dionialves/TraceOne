package br.com.scriptping.fiber;

import br.com.scriptping.hosts.HostRepository;
import br.com.scriptping.hosts.ManagedHost;
import br.com.scriptping.datacom.DatacomOnuDiscovery;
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
    @Test void rescansWithoutDuplicatesAndKeepsTheInventoryWhenDiscoveryIsEmpty() throws Exception {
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
        var inventory = new FiberInventory(jdbc, hosts, discovery,
            new TransactionTemplate(new DataSourceTransactionManager(data)));
        var first = List.of(
            new DatacomOnuDiscovery.Onu("1/1/1", "7", null, null, null, null, null, null),
            new DatacomOnuDiscovery.Onu("1/1/1", "8", null, null, null, null, null, null));
        var second = List.of(new DatacomOnuDiscovery.Onu("1/1/1", "7", null, null, new BigDecimal("-19.43"), null, "DOWN", "DACMED8CF2E5"));
        when(discovery.discover("42")).thenReturn(first, second, List.of());

        assertThat(inventory.register(List.of("42", "42"))).isEqualTo(1);
        assertThat(inventory.register(List.of("42"))).isZero();
        assertThat(inventory.scan("42")).isEqualTo(new FiberInventory.ScanResult(2, 2, 0));
        assertThat(inventory.scan("42")).isEqualTo(new FiberInventory.ScanResult(1, 0, 1));
        var clients = inventory.clients();
        var lastScan = inventory.olt("42").lastScan();
        assertThat(clients).extracting(FiberInventory.Onu::present).containsExactly(true, false);
        assertThat(clients.getFirst().serialNumber()).isEqualTo("DACMED8CF2E5");
        assertThat(clients.getFirst().operationalState()).isEqualTo("DOWN");
        assertThat(clients.getFirst().signal()).isEqualByComparingTo("-19.43");
        assertThatThrownBy(() -> inventory.scan("42")).isInstanceOf(ResponseStatusException.class);
        assertThat(inventory.clients()).isEqualTo(clients);
        assertThat(inventory.olt("42").lastScan()).isEqualTo(lastScan);
    }
}
