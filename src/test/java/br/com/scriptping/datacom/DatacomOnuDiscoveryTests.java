package br.com.scriptping.datacom;

import br.com.scriptping.fiber.ScannedOnu;
import java.io.IOException;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DatacomOnuDiscoveryTests {
    @Test void readsProvisionedOnusAndServiceVlansOverTheCli() throws Exception {
        var cli = mock(DatacomCli.class);
        when(cli.command("show interface gpon brief")).thenReturn("""
            Chassis / Slot / Port   Admin State   Oper State
            ------------------------------------------------
            1/1/1                  Up            Up
            1 / 1 / 2              Up            Down
            """);
        when(cli.command("show running-config interface gpon 1/1/1")).thenReturn("""
            interface gpon 1/1/1
             onu 2
              name "Cliente exemplo"
              serial-number DACM0000115C
             !
             onu 3
              serial-number DACM0000115D
             !
             onu 4
              serial-number DACM0000115E
             !
            !
            """);
        when(cli.command("show running-config interface gpon 1/1/2")).thenReturn("""
            interface gpon 1/1/2
             no shutdown
            !
            """);
        when(cli.command("show running-config service-port")).thenReturn("""
            service-port 1 gpon 1/1/1 onu 2 gem 1 match vlan vlan-id 50 action vlan replace vlan-id 300
            service-port 2 gpon 1/1/1 onu 2 gem 2 match vlan vlan-id 40
             action vlan add vlan-id 200
            service-port 3 gpon 1/1/1 onu 2 gem 3 match vlan vlan-id 10 action vlan replace vlan-id 300
            """);
        when(cli.command("show interface gpon 1/1/1 onu 2")).thenReturn("ONU MAC Address : aa-bb-cc-dd-ee-ff\n Operational state : Up");
        when(cli.command("show interface gpon 1/1/1 onu 2 optical-info"))
            .thenReturn("Rx Optical Power [dBm]: -22.10\nOLT RX Power (dBm) : -24.60");
        when(cli.command("show interface gpon 1/1/1 onu 3")).thenThrow(new DatacomCli.CommandRejectedException());
        when(cli.command("show interface gpon 1/1/1 onu 3 optical-info")).thenReturn("OLT RX Power : -24.60 dBm");

        when(cli.command("show interface gpon 1/1/1 onu 4")).thenReturn("RX Power : -21.30 dBm\n Operational state : Down");

        when(cli.command("show interface transceivers gpon status")).thenReturn("""
            Transceiver ID | Tx-Fault | Rx-Los
            gpon 1/1/1 | No | Yes
            gpon 1/1/2 | No | Yes
            gpon 1/1/3 | Yes | Yes
            """);
        when(cli.command("show platform")).thenReturn("1 DM4612 - -");
        var reading = DatacomOnuDiscovery.collect(cli);
        assertThat(reading.ponCount()).isEqualTo(2);
        assertThat(reading.activePons()).isEqualTo(2);
        assertThat(reading.model()).isEqualTo("DM4612");
        assertThat(reading.onus()).containsExactly(
            new ScannedOnu("1/1/1", "2", "Cliente exemplo", "AA:BB:CC:DD:EE:FF",
                new BigDecimal("-22.10"), "200, 300", "UP", "DACM0000115C"),
            new ScannedOnu("1/1/1", "3", null, null, null, null, null, "DACM0000115D"),
            new ScannedOnu("1/1/1", "4", null, null, new BigDecimal("-21.30"), null, "DOWN", "DACM0000115E"));
        verify(cli, never()).command("show interface link");
    }

    @Test void readsOperationalOpticalPowerWithoutTreatingTheSerialAsMac() {
        String detail = """
             Serial Number           : DACMED8CF2E5
             Rx Optical Power [dBm]  : -24.56
             Tx Optical Power [dBm]  : 2.60
            """;
        assertThat(DatacomOnuDiscovery.rx(detail)).isEqualByComparingTo("-24.56");
        assertThat(DatacomOnuDiscovery.mac(detail)).isNull();
    }

    @Test void rejectsUnrecognizedConfigurationAndAllowsOnlyScopedReadCommands() {
        assertThatThrownBy(() -> DatacomOnuDiscovery.configuredOnus("1/1/1", "permission denied"))
            .isInstanceOf(IOException.class);
        assertThat(DatacomCli.allowed("show running-config interface gpon 1/1/1")).isTrue();
        assertThat(DatacomCli.allowed("show running-config service-port")).isTrue();
        assertThat(DatacomCli.allowed("show interface gpon 1/1/1 onu 1 optical-info")).isTrue();
        assertThat(DatacomCli.allowed("show interface gpon 1/1/1 onu 1 optical-info\nconfig")).isFalse();
    }
}
