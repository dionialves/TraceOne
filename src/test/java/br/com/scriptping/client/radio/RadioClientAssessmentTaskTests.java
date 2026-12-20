package br.com.scriptping.client.radio;

import br.com.scriptping.accesspoint.*;
import br.com.scriptping.equipment.EquipmentProvider;
import br.com.scriptping.ingestion.ClientPingSessions;
import br.com.scriptping.ixc.IxcClient;
import br.com.scriptping.scheduling.ScheduledTask;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RadioClientAssessmentTaskTests {
    static final String MAC = "AA:BB:CC:DD:EE:FF";
    AccessPointService aps;
    LatencyAssessmentService latency;
    RadioClientService clients;
    AtomicLong now;
    Clock clock;
    RadioClientAssessmentTask task;
    List<ScheduledTask.Detail> details;
    ScheduledTask.Context context;
    @BeforeEach void setup() throws Exception {
        aps = mock(AccessPointService.class); latency = mock(LatencyAssessmentService.class); clients = mock(RadioClientService.class);
        now = new AtomicLong(100000); clock = mock(Clock.class); when(clock.millis()).thenAnswer(c -> now.get());
        task = new RadioClientAssessmentTask(aps, latency, clients, clock, millis -> now.addAndGet(millis));
        details = new ArrayList<>(); context = new ScheduledTask.Context("execution", details::add);
        when(latency.ready()).thenReturn(true);
        when(aps.list()).thenReturn(List.of(ap("one", true), ap("two", true)));
        when(latency.prepareScheduled(anyString(), any())).thenAnswer(c -> prepared(c.getArgument(0), true));
        when(aps.read(anyString(), eq("wireless"), isNull(), eq(false))).thenAnswer(c -> snapshot());
        when(latency.startScheduled(any(), eq(30), eq("task:execution"))).thenAnswer(c -> view(c.getArgument(0), false));
        when(latency.read(anyString(), anyString(), eq("task:execution"))).thenAnswer(c -> view(prepared(c.getArgument(0), true), true));
        when(latency.measurements(any())).thenCallRealMethod();
    }
    AccessPointService.Row ap(String id, boolean available) {
        return new AccessPointService.Row(id, "AP " + id, "192.0.2.1", "MikroTik", "", 1, null, available, List.of(), "ACTIVE", null);
    }
    EquipmentProvider.Snapshot snapshot() { return new EquipmentProvider.Snapshot(now.get(), List.of(Map.of("mac-address", MAC, "signal", "-60")), null); }
    IxcClient.Login login() throws Exception {
        var ctor = IxcClient.Login.class.getDeclaredConstructor(com.fasterxml.jackson.databind.JsonNode.class, String.class);
        ctor.setAccessible(true);
        return ctor.newInstance(new ObjectMapper().readTree("{\"login\":\"alice\",\"ip\":\"192.0.2.10\"}"), MAC);
    }
    LatencyAssessmentService.Prepared prepared(String host, boolean ixcAvailable) throws Exception {
        return new LatencyAssessmentService.Prepared(host, snapshot(), ixcAvailable ? List.of(login()) : List.of(), List.of(
            new LatencyAssessmentService.Target("AP", "", "192.0.2.1", null),
            new LatencyAssessmentService.Target("alice", MAC, ixcAvailable ? "192.0.2.10" : "", ixcAvailable ? null : "IXC indisponível")), ixcAvailable);
    }
    LatencyAssessmentService.View view(LatencyAssessmentService.Prepared prepared, boolean complete) {
        var samples = complete ? Collections.nCopies(30, new ClientPingSessions.Point(now.get(), 2d, 0d, "SUCCESS")) : List.<ClientPingSessions.Point>of();
        return new LatencyAssessmentService.View(prepared.host(), 100000, now.get() + (complete ? 0 : 60000),
            prepared.targets().stream().map(target -> new LatencyAssessmentService.Result(target, samples)).toList(), 30, complete, false);
    }
    @Test void evaluatesSequentiallyWithThirtyPacketsThenPersistsOneBatchPerAp() throws Exception {
        var result = task.execute(Map.of(), context);
        assertThat(result.partial()).isFalse();
        var batches = org.mockito.ArgumentCaptor.forClass(RadioCollection.Batch.class);
        verify(clients, times(2)).persistCollection(batches.capture());
        for (var batch : batches.getAllValues()) {
            assertThat(batch.samples()).hasSize(30);
            assertThat(batch.samples().getLast().at() - batch.samples().getFirst().at()).isEqualTo(29000);
            assertThat(batch.tests()).singleElement().satisfies(t -> {
                assertThat(t.data().get("total")).isEqualTo(30); assertThat(t.data().get("latency")).isEqualTo(2d);
            });
            assertThat(batch.samples().getFirst().observedLogins()).containsExactly("alice");
            assertThat(batch.samples().getFirst().raw()).containsEntry("ip-address", "192.0.2.10");
        }
        var ordered = inOrder(latency, clients);
        ordered.verify(latency).reserve("one", "task:execution");
        ordered.verify(clients).persistCollection(argThat(b -> b.host().equals("one")));
        ordered.verify(latency).stop("one", "one", "task:execution");
        ordered.verify(latency).release("one", "task:execution");
        ordered.verify(latency).reserve("two", "task:execution");
        assertThat(details.stream().filter(d -> d.state().equals("COMPLETED"))).hasSize(2);
    }
    private void manualAp() {
        when(aps.host("one")).thenReturn(new br.com.scriptping.zabbix.Host("one", "AP one", "192.0.2.1", List.of()));
        when(aps.configuration("one")).thenReturn(new AccessPointService.ConfigurationView(
            "one", "AP one", "192.0.2.1", "MikroTik", "reader", 8728, true, true, "ACTIVE", "", false));
    }

    @Test void manualRefreshReusesTheThirtySamplesAndStreamsEachStage() throws Exception {
        manualAp();
        var steps = new ArrayList<RadioClientAssessmentTask.Step>();
        var committed = new java.util.concurrent.atomic.AtomicBoolean();
        String result = task.refresh("one", "execution", new RadioClientAssessmentTask.Progress(steps::add,
            () -> {}, () -> committed.set(true)));
        assertThat(result).contains("1 clientes identificados");
        assertThat(committed).isTrue();
        assertThat(steps.stream().filter(step -> step.message().startsWith("Coletando amostra wireless")).toList())
            .hasSize(30).allSatisfy(step -> assertThat(step.progressKey()).isEqualTo("wireless-samples"))
            .last().satisfies(step -> assertThat(step.message()).isEqualTo("Coletando amostra wireless 30 de 30."));
        verify(clients).persistCollection(argThat(batch -> batch.host().equals("one") && batch.samples().size() == 30));
        verify(latency, never()).reserve(eq("two"), any());
        verify(latency).release("one", "task:execution");
    }

    @Test void manualCancellationStopsProbesAndDoesNotPersist() throws Exception {
        manualAp();
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        var progress = new RadioClientAssessmentTask.Progress(step -> {
            if (step.message().startsWith("Coletando amostra wireless 1 ")) cancelled.set(true);
        }, () -> {
            if (cancelled.get()) throw new java.util.concurrent.CancellationException();
        }, () -> fail("Cancelled operation must not commit"));
        assertThatThrownBy(() -> task.refresh("one", "execution", progress))
            .isInstanceOf(java.util.concurrent.CancellationException.class);
        verify(latency).stop("one", "one", "task:execution");
        verify(latency).release("one", "task:execution");
        verifyNoInteractions(clients);
    }

    @Test void failedApDoesNotStopRemainingInventory() throws Exception {
        when(aps.read("one", "wireless", null, false)).thenThrow(new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Tempo limite de comunicação excedido (timeout)."));
        assertThat(task.execute(Map.of(), context).partial()).isTrue();
        verify(clients).persistCollection(argThat(b -> b.host().equals("two")));
        verify(latency).release("one", "task:execution");
        assertThat(details).anyMatch(d -> d.hostId().equals("one") && d.state().equals("FAILED") && d.message().contains("timeout"));
    }
    @Test void unavailableIxcPreservesObservationsButReportsMissingLatency() throws Exception {
        when(aps.list()).thenReturn(List.of(ap("one", true)));
        when(latency.prepareScheduled(eq("one"), any())).thenAnswer(c -> prepared("one", false));
        when(latency.read(anyString(), anyString(), anyString())).thenAnswer(c -> view(prepared("one", false), true));
        assertThat(task.execute(Map.of(), context).partial()).isFalse();
        assertThat(details.getLast().state()).isEqualTo("COMPLETED");
        var batch = org.mockito.ArgumentCaptor.forClass(RadioCollection.Batch.class);
        verify(clients).persistCollection(batch.capture());
        assertThat(batch.getValue().samples().getFirst().observedLogins()).isEmpty();
        assertThat(batch.getValue().tests()).isEmpty();
        assertThat(details.getLast().message()).contains("IXC indisponível");
    }
    @Test void interruptionStopsProbesReleasesApAndDoesNotPersistIncompleteBatch() throws Exception {
        var interrupted = new RadioClientAssessmentTask(aps, latency, clients, clock,
            millis -> { throw new InterruptedException(); });
        assertThatThrownBy(() -> interrupted.execute(Map.of(), context)).isInstanceOf(InterruptedException.class);
        verify(latency).stop("one", "one", "task:execution"); verify(latency).release("one", "task:execution");
        verify(latency, never()).reserve("two", "task:execution"); verifyNoInteractions(clients);
        assertThat(details.getLast().state()).isEqualTo("INTERRUPTED");
    }
    @Test void unavailableCollectorStillCollectsWirelessAndCompletes() throws Exception {
        when(latency.ready()).thenReturn(false);
        assertThat(task.execute(Map.of(), context).partial()).isFalse();
        var batches = org.mockito.ArgumentCaptor.forClass(RadioCollection.Batch.class);
        verify(clients, times(2)).persistCollection(batches.capture());
        for (var batch : batches.getAllValues()) {
            assertThat(batch.samples()).hasSize(30);
            assertThat(batch.tests()).isEmpty();
        }
        verify(latency, never()).startScheduled(any(), anyInt(), anyString());
        assertThat(details.getLast().state()).isEqualTo("COMPLETED");
        assertThat(details.getLast().message()).contains("latência incompleta ou indisponível");
    }
    @Test void failureToPersistIsReportedAfterConnectionWithoutRepeatingMeasurements() throws Exception {
        doThrow(new IllegalStateException("database offline")).when(clients).persistCollection(any());
        assertThat(task.execute(Map.of(), context).partial()).isFalse();
        verify(latency, times(2)).startScheduled(any(), eq(30), anyString());
        verify(latency).release("one", "task:execution"); verify(latency).release("two", "task:execution");
        assertThat(details.stream().filter(d -> d.state().equals("COMPLETED") && d.message().contains("gravação"))).hasSize(2);
    }
    @Test void staleSnapshotsCannotManufactureHistoricalCoverage() throws Exception {
        when(aps.list()).thenReturn(List.of(ap("one", true)));
        var stale = snapshot();
        when(aps.read(anyString(), eq("wireless"), isNull(), eq(false))).thenReturn(stale,
            new EquipmentProvider.Snapshot(stale.measuredAt() + 1, stale.rows(), null));
        assertThat(task.execute(Map.of(), context).partial()).isFalse();
        assertThat(details.getLast().state()).isEqualTo("COMPLETED");
        var batch = org.mockito.ArgumentCaptor.forClass(RadioCollection.Batch.class);
        verify(clients).persistCollection(batch.capture());
        assertThat(batch.getValue().samples()).hasSize(1);
    }
    @Test void incompleteClientLatencyDoesNotChangeSuccessfulApStatus() throws Exception {
        when(aps.list()).thenReturn(List.of(ap("one", true)));
        when(latency.read(anyString(), anyString(), anyString())).thenAnswer(c -> {
            var result = new LatencyAssessmentService.Result(prepared("one", true).targets().getLast(),
                List.of(new ClientPingSessions.Point(now.get(), 2d, 0d, "SUCCESS")));
            return new LatencyAssessmentService.View("one", 100000, now.get(), List.of(result), 30, false, true);
        });
        assertThat(task.execute(Map.of(), context).partial()).isFalse();
        assertThat(details.getLast().state()).isEqualTo("COMPLETED");
        assertThat(details.getLast().message()).contains("latência incompleta");
        verify(clients).persistCollection(argThat(b -> b.samples().size() == 30
            && b.tests().size() == 1 && b.tests().getFirst().data().get("total").equals(1)));
    }
    @Test void lossOfWirelessReadAfterConnectionDoesNotFailTheApOrOverwriteHistory() throws Exception {
        when(aps.list()).thenReturn(List.of(ap("one", true)));
        when(aps.read("one", "wireless", null, false)).thenReturn(snapshot())
            .thenThrow(new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT));
        assertThat(task.execute(Map.of(), context).partial()).isFalse();
        assertThat(details.getLast().state()).isEqualTo("COMPLETED");
        verify(clients).persistInventory(argThat(batch -> batch.discovered().size() == 1 && batch.samples().isEmpty()));
        verify(clients, never()).persistCollection(any());
        verify(latency).release("one", "task:execution");
    }
    @Test void wirelessWarningFromConnectedApReportsSuccessWithoutOverwritingHistory() throws Exception {
        when(aps.list()).thenReturn(List.of(ap("one", true)));
        when(aps.read("one", "wireless", null, false)).thenReturn(
            new EquipmentProvider.Snapshot(now.get(), List.of(), "Consulta wireless incompleta."));
        assertThat(task.execute(Map.of(), context).partial()).isFalse();
        assertThat(details.getLast().state()).isEqualTo("COMPLETED");
        assertThat(details.getLast().message()).contains("Consulta wireless incompleta");
        verifyNoInteractions(clients);
    }
    @Test void allConnectionFailuresFailTheTask() {
        when(aps.read(anyString(), eq("wireless"), isNull(), eq(false)))
            .thenThrow(new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT));
        assertThatThrownBy(() -> task.execute(Map.of(), context)).isInstanceOf(IllegalStateException.class);
        assertThat(details.stream().filter(d -> d.state().equals("FAILED"))).hasSize(2);
        verifyNoInteractions(clients);
    }
    @Test void unavailableAndBusyApsAreReportedWithoutChangingClientRecords() {
        when(aps.list()).thenReturn(List.of(ap("one", false), ap("two", true)));
        doThrow(new ResponseStatusException(HttpStatus.CONFLICT)).when(latency).reserve("two", "task:execution");
        assertThatThrownBy(() -> task.execute(Map.of(), context)).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(clients);
        assertThat(details.getLast().message()).contains("ocupado");
    }
}
