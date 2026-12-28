package br.com.scriptping.availability;

import br.com.scriptping.aggregation.MinuteAggregationService;
import br.com.scriptping.cleanup.RawCleanup;
import java.time.Instant;
import java.util.HashMap;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.TaskScheduler;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AvailabilitySchedulesTests {
    @Test
    void manualCleanupReservesSchedulerAndDoesNotOverlap() {
        var settings = mock(AvailabilitySettings.class);
        when(settings.current()).thenReturn(AvailabilitySettings.seed());
        var scheduler = mock(TaskScheduler.class);
        var raw = mock(RawCleanup.class);
        var summaries = mock(MinuteAggregationService.class);
        var schedules = new AvailabilitySchedules(settings, scheduler, raw, summaries);

        assertThat(schedules.requestCleanup()).isTrue();
        assertThat(schedules.running()).isTrue();
        assertThat(schedules.requestCleanup()).isFalse();
        verifyNoInteractions(raw);
        var job = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(job.capture(), any(Instant.class));
        job.getValue().run();
        verify(raw).cleanup();
        verify(summaries).deleteMarkedHistory(1000);
        assertThat(schedules.running()).isFalse();
    }

    @Test
    void cannotRequestManualCleanupWhenDisabled() {
        var settings = mock(AvailabilitySettings.class);
        var values = new HashMap<>(AvailabilitySettings.seed().values());
        values.put("cleanup", 0d);
        when(settings.current()).thenReturn(new AvailabilitySettings.Values(values));
        var scheduler = mock(TaskScheduler.class);
        var schedules = new AvailabilitySchedules(settings, scheduler,
            mock(RawCleanup.class), mock(MinuteAggregationService.class));

        assertThat(schedules.requestCleanup()).isFalse();
        assertThat(schedules.running()).isFalse();
        verifyNoInteractions(scheduler);
    }
}
