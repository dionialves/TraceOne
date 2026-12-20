package br.com.scriptping.fiber;

import br.com.scriptping.zabbix.ZabbixClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OltMonitoringTests {
    @Test
    void groupsSnmpTrafficDirectionsAndQueriesOnlyTheSelectedInterface() throws Exception {
        var zabbix = mock(ZabbixClient.class);
        var json = new ObjectMapper();
        when(zabbix.configured()).thenReturn(true);
        when(zabbix.oltItems("42")).thenReturn(json.readTree("""
            [
              {"itemid":"1","name":"Interface PON1: Bits received","key_":"net.if.in[ifHCInOctets.15]",
               "units":"bps","value_type":"3","lastclock":"100","lastvalue":"200"},
              {"itemid":"2","name":"Interface PON1: Bits sent","key_":"net.if.out[ifHCOutOctets.15]",
               "units":"bps","value_type":"3","lastclock":"100","lastvalue":"300"},
              {"itemid":"3","name":"Interface PON2: Bits received","key_":"net.if.in[ifHCInOctets.16]",
               "units":"bps","value_type":"3"},
              {"itemid":"4","name":"CPU utilization","key_":"system.cpu.util","units":"%","value_type":"0","lastclock":"100","lastvalue":"34.25"}
            ]
            """));
        when(zabbix.numericHistory(eq(3), eq(List.of("1", "2")), anyLong())).thenReturn(json.readTree("""
            [{"itemid":"1","clock":"102","value":"8"},{"itemid":"1","clock":"101","value":"7"}]
            """));

        var monitoring = new OltMonitoring(zabbix);
        long earliestStart = Instant.now().minus(Duration.ofHours(24)).getEpochSecond();
        var initial = monitoring.read("42", null);
        assertThat(initial.metrics().get("cpu")).containsExactly(
            new OltMonitoring.Series("CPU utilization", "%", "34.25", 100, List.of()));

        var ap = monitoring.readTraffic("42", null);
        assertThat(ap.selectedInterface()).isEqualTo("15");
        assertThat(ap.metrics()).containsOnlyKeys("traffic");

        var result = monitoring.read("42", "15");

        assertThat(result.interfaces()).containsExactly(
            new OltMonitoring.Interface("15", "PON1"), new OltMonitoring.Interface("16", "PON2"));
        assertThat(result.metrics()).containsOnlyKeys("traffic");
        assertThat(result.metrics().get("traffic").getFirst().points())
            .containsExactly(new OltMonitoring.Point(101, 7), new OltMonitoring.Point(102, 8));
        long latestStart = Instant.now().minus(Duration.ofHours(24)).getEpochSecond();
        verify(zabbix, times(3)).numericHistory(eq(3), eq(List.of("1", "2")),
            longThat(since -> since >= earliestStart && since <= latestStart));
        verify(zabbix, never()).numericHistory(eq(0), anyList(), anyLong());
    }

    @Test
    void recognizesDatacomTrafficByLocalizedItemName() throws Exception {
        var zabbix = mock(ZabbixClient.class);
        var json = new ObjectMapper();
        when(zabbix.configured()).thenReturn(true);
        when(zabbix.oltItems("42")).thenReturn(json.readTree("""
            [
              {"itemid":"1","name":"Interface gigabit-ethernet-1/1/1: Tráfego entrada",
               "key_":"datacom.rx[15]","units":"bps","value_type":"3","lastclock":"100","lastvalue":"0"},
              {"itemid":"2","name":"Interface gigabit-ethernet-1/1/1: Tráfego saída",
               "key_":"datacom.tx[15]","units":"bps","value_type":"3","lastclock":"100","lastvalue":"12260"},
              {"itemid":"3","name":"Interface gigabit-ethernet-1/1/2: Tráfego entrada",
               "key_":"datacom.rx[16]","units":"Bps","value_type":"3","lastclock":"100","lastvalue":"2000"},
              {"itemid":"4","name":"Interface ten-gigabit-ethernet-1/1/1: Tráfego saída",
               "key_":"datacom.tx[17]","units":"bps","value_type":"3"},
              {"itemid":"5","name":"Interface ten-gigabit-ethernet-1/1/2: Velocidade",
               "key_":"datacom.speed[18]","units":"bps","value_type":"3"}
            ]
            """));
        when(zabbix.numericHistory(eq(3), eq(List.of("1", "2")), anyLong())).thenReturn(json.createArrayNode());
        when(zabbix.numericHistory(eq(3), eq(List.of("3")), anyLong())).thenReturn(json.createArrayNode());
        var monitoring = new OltMonitoring(zabbix);
        assertThat(monitoring.read("42", null).selectedInterface()).isEqualTo("gigabit-ethernet-1/1/2");
        var result = monitoring.read("42", "gigabit-ethernet-1/1/1");

        assertThat(result.interfaces()).extracting(OltMonitoring.Interface::name).containsExactly(
            "gigabit-ethernet-1/1/1", "gigabit-ethernet-1/1/2", "ten-gigabit-ethernet-1/1/1");
        assertThat(result.metrics().get("traffic")).extracting(OltMonitoring.Series::latest)
            .containsExactly("0", "12260");
        verify(zabbix).numericHistory(eq(3), eq(List.of("1", "2")), anyLong());
    }
}
