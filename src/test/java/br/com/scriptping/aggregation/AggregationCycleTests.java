package br.com.scriptping.aggregation;

import br.com.scriptping.availability.AvailabilitySettings;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AggregationCycleTests {
    @Test void givesTheMinutePriorityAndDefersHistoryUnderPoolPressure() {
        var settings=mock(AvailabilitySettings.class);
        when(settings.current()).thenReturn(AvailabilitySettings.seed());
        when(settings.number("cyclePool")).thenReturn(70);
        var pool=mock(HikariDataSource.class);
        var metrics=mock(HikariPoolMXBean.class);
        when(pool.getHikariPoolMXBean()).thenReturn(metrics);
        when(pool.getMaximumPoolSize()).thenReturn(10);
        when(metrics.getActiveConnections()).thenReturn(7);
        var worker=mock(MinuteAggregationScheduled.class);
        var schedule=new AggregationServiceSchedule(settings,worker,pool);
        schedule.reset(null,0);
        assertThat(schedule.nextAt(2)).isEqualTo(120000L);
        assertThat(schedule.nextAt(5)).isEqualTo(300000L);
        when(worker.run(any(),any())).thenAnswer(call->{
            AggregationCycle cycle=call.getArgument(0);
            Supplier<String> guard=call.getArgument(1);
            if (cycle.minutes()==1) {
                assertThat(guard.get()).isNull();
                return "COMPLETED";
            }
            assertThat(cycle.minutes()).isEqualTo(2);
            assertThat(guard.get()).isEqualTo("OVERLOAD");
            return "OVERLOAD";
        });
        assertThat(schedule.due(System.currentTimeMillis())).isOne();
        schedule.dispatch();
        assertThat(schedule.due(System.currentTimeMillis())).isEqualTo(2);
        schedule.dispatch();
        assertThat(schedule.due(System.currentTimeMillis())).isEqualTo(5);
    }

    @Test void historyYieldsBetweenBatchesWhenMinuteBecomesDue() {
        var service=mock(MinuteAggregationService.class);
        var cycle=AggregationCycle.of(AvailabilitySettings.seed(),2);
        when(service.progress()).thenReturn(new MinuteAggregationService.Progress(5,5,null,System.currentTimeMillis(),5));
        when(service.promoteBatch(any(),anyLong(),eq(cycle),anyInt()))
            .thenReturn(new MinuteAggregationService.Promotion(1,true,200,300));
        var worker=new MinuteAggregationScheduled(service,1000);
        var checks=new java.util.concurrent.atomic.AtomicInteger();
        assertThat(worker.run(cycle,()->checks.getAndIncrement()==0?null:"PRIORITY")).isEqualTo("PRIORITY");
        verify(service).promoteBatch(any(),anyLong(),eq(cycle),eq(1000));
    }
}
