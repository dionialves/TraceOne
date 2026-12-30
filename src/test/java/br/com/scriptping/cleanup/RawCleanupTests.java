package br.com.scriptping.cleanup;

import br.com.scriptping.availability.AvailabilitySettings;
import java.util.HashMap;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.test.util.ReflectionTestUtils;
import static org.mockito.Mockito.*;

class RawCleanupTests {
    @Test void yieldsIncompleteRawSweepToReceiptsAfterConfiguredBatchLimit() {
        var store = mock(CleanupStore.class);
        var settings = mock(AvailabilitySettings.class);
        var values = new HashMap<>(AvailabilitySettings.seed().values());
        values.put("cleanupCycleBatches", 1d);
        when(settings.current()).thenReturn(new AvailabilitySettings.Values(values));
        when(store.begin(15)).thenReturn(new CleanupStore.Sweep(0,0,200000,true));
        when(store.step(Long.MAX_VALUE,100000,1000,15)).thenReturn(new CleanupStore.Step(100000,200000,1,false));
        var cleanup = new RawCleanup(store,new CleanupQueue(),true,false,2880,1000);
        ReflectionTestUtils.setField(cleanup,"settings",settings);
        var observer=mock(RawCleanup.Observer.class);
        cleanup.cleanup(observer);
        verify(store).step(Long.MAX_VALUE,100000,1000,15);
        verify(store).deleteReceipts(anyLong(),eq(1000),eq(15));
        verify(observer).limited();
        verify(observer).raw(1,100000,200000);
        verify(observer).stage("RECEIPTS");
    }

    @Test void retriesSameDurableSweepWithSmallerLimits() {
        var store = mock(CleanupStore.class);
        var settings = mock(AvailabilitySettings.class);
        var values = new HashMap<>(AvailabilitySettings.seed().values());
        values.put("cleanupRetryDelay", 1d);
        values.put("cleanupWindow", 100d);
        values.put("cleanupBatch", 4d);
        when(settings.current()).thenReturn(new AvailabilitySettings.Values(values));
        when(store.begin(15)).thenReturn(new CleanupStore.Sweep(0, 0, 100, true));
        when(store.step(Long.MAX_VALUE, 100, 4, 15)).thenThrow(new QueryTimeoutException("timeout"));
        when(store.step(Long.MAX_VALUE, 50, 2, 15))
            .thenReturn(new CleanupStore.Step(50, 100, 2, false), new CleanupStore.Step(100, 100, 1, true));
        var cleanup = new RawCleanup(store, new CleanupQueue(), true, false, 2880, 4);
        ReflectionTestUtils.setField(cleanup, "settings", settings);

        cleanup.cleanup();
        verify(store).begin(15);
        verify(store).step(Long.MAX_VALUE, 100, 4, 15);
        verify(store, times(2)).step(Long.MAX_VALUE, 50, 2, 15);
    }
}
