package br.com.scriptping.fiber;

import br.com.scriptping.scheduling.ScheduledTask;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class OltRefreshTaskTests {
    @Test
    void continuesAfterAnOltFailsAndReportsEachResult() throws InterruptedException {
        var inventory = mock(FiberInventory.class);
        when(inventory.olts()).thenReturn(List.of(olt("1"), olt("2")));
        when(inventory.scan("1")).thenThrow(
            new ResponseStatusException(HttpStatus.CONFLICT, "Escaneamento em andamento."));
        when(inventory.scan("2")).thenReturn(new FiberInventory.ScanResult(5, 2, 3));
        var details = new ArrayList<ScheduledTask.Detail>();

        var result = new OltRefreshTask(inventory).execute(Map.of(),
            new ScheduledTask.Context("execution", details::add));

        assertThat(result.partial()).isTrue();
        assertThat(details).containsExactly(
            new ScheduledTask.Detail("1", "OLT 1", "RUNNING", "Atualizando OLT e ONUs."),
            new ScheduledTask.Detail("1", "OLT 1", "FAILED", "Escaneamento em andamento."),
            new ScheduledTask.Detail("2", "OLT 2", "RUNNING", "Atualizando OLT e ONUs."),
            new ScheduledTask.Detail("2", "OLT 2", "COMPLETED", "5 ONUs encontradas, 2 incluídas e 3 atualizadas."));
        var order = inOrder(inventory);
        order.verify(inventory).scan("1");
        order.verify(inventory).scan("2");
    }

    private static FiberInventory.Olt olt(String id) {
        return new FiberInventory.Olt(id, "OLT " + id, null, null, null, List.of(), null, null, 0, 0, 0, null, 0);
    }
}
