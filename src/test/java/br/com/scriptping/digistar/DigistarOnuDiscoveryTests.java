package br.com.scriptping.digistar;

import br.com.scriptping.fiber.ScannedOnu;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DigistarOnuDiscoveryTests {
    @Test
    void collectsProvisionedOnusAndCountsAFreePonWithAnOpticalModule() throws Exception {
        var cli = mock(DigistarCli.OltShell.class);
        when(cli.read("port status")).thenReturn("""
            admin-stats oper-stats speed duplex packet size Flags
              xeth-1 up up 10000 FULL 9000 -
              gpon-1 up up 2500 FULL 9000 -
              gpon-2 up down 2500 FULL 9000 -
              gpon-8 up up 2500 FULL 9000 -
            """);
        when(cli.read("bridge show")).thenReturn("""
            VLAN  SLAN      XLATE-TO  Type      BRIDGE             Physical        GTP  TD  FLAGS  State
              102   -     Tg  -         Downlink  gpon-1-127-501-102 gpononu/1/127   1    -   -      UP
              61    -     Tg  -         Downlink  gpon-1-127-502-61  gpononu/1/127   1    -   -      UP
              61    -     Tg  -         Downlink  gpon-1-127-503-61  gpononu/1/127   1    -   -      UP
              61    -     Tg  -         Downlink  gpon-1-128-506-61  gpononu/1/128   1    -   UNI    DOWN
              200   -     Tg  -         Uplink    uplink             xeth-1           -    -   -      UP
            """);
        when(cli.read("onu showall 1")).thenReturn("""
            Name Link active Serial Number OMCI config FW Version
            1 1/127 UP DGST21400004 OK SFU_D_7.5.12
            Cliente 1/128 DOWN DGST3410d66a -
            """);
        when(cli.read("onu show 1")).thenReturn(freeIds(1, 126));
        when(cli.read("onu showall 2")).thenReturn("Name Link active Serial Number OMCI config");
        when(cli.read("onu show 2")).thenReturn(freeIds(2, 128));
        when(cli.read("onu showall 8")).thenReturn("Name Link active Serial Number OMCI config");
        when(cli.read("onu show 8")).thenReturn(freeIds(8, 128));
        when(cli.read("olt show all")).thenReturn("""
            Port    Temp  Volt    Tx Bias  Tx Power   Detected
              gpon-2  47c   3.88V   10mA     7.65 dBm   FIBERMAX FPL46430CI-43
              gpon-8                                    SFP NOT PRESENT
            """);
        when(cli.read("show version")).thenReturn("DOLT 14408");
        when(cli.read("onu status 1/127")).thenReturn("""
            ONU  Link  FEC      OLT Rx Power  ONU Rx Power  Firmware upgrade  Progress
              1/127  UP  Enabled  -29.21 dBm    -20.97 dBm    Inactive
            """);

        var reading = DigistarOnuDiscovery.collect(cli);
        assertThat(reading.model()).isEqualTo("DOLT 14408");
        assertThat(reading.activePons()).isEqualTo(2);
        assertThat(reading.ports()).isEqualTo(List.of("1", "2", "8"));
        assertThat(reading.onus()).containsExactly(
            new ScannedOnu("1", "127", null, null, new BigDecimal("-20.97"), "61, 102", "UP", "DGST21400004", "501, 502, 503", null),
            new ScannedOnu("1", "128", "Cliente", null, null, "61", "DOWN", "DGST3410d66a", "506", null));
        verify(cli, never()).read("onu status 1/128");
    }

    @Test
    void rejectsAnInventoryMissingAProvisionedOnu() {
        assertThatThrownBy(() -> DigistarOnuDiscovery.onus("1", """
            Name Link active Serial Number OMCI config
            1/127 UP DGST21400004 OK
            """, freeIds(1, 126))).isInstanceOf(IOException.class);
    }

    @Test
    void usesOnuAddressInsteadOfTheListRowNumber() throws IOException {
        var onus = DigistarOnuDiscovery.onus("1", """
            Name Link active Serial Number OMCI config FW Version
              1    1/76  UP    DACMed548269  OK    SFU_V5.6.0
              2    1/80  DOWN  DGST21522ede  Idle
            """, "  === Free ONU IDs for link 1 ===\n\n  "
            + IntStream.rangeClosed(1, 128).filter(id -> id != 76 && id != 80)
                .mapToObj(Integer::toString).collect(Collectors.joining("   ")));
        assertThat(onus).extracting(ScannedOnu::index).containsExactly("1:76", "1:80");
        assertThat(onus).extracting(ScannedOnu::operationalState).containsExactly("UP", "DOWN");
    }

    @Test
    void selectsAllBridgesByExactPonAndOnuInTheName() {
        var bridges = DigistarOnuDiscovery.onuBridges("""
            100 - Tg - Downlink gpon-1-12-501-100 gpononu/1/12 1 - - UP
            200 - Tg - Downlink gpon-1-12-502-200 gpononu/1/12 1 - - DOWN
            200 - Tg - Downlink gpon-1-127-502-200 gpononu/1/127 1 - - UP
            200 - Tg - Downlink gpon-2-12-502-200 gpononu/2/12 1 - - UP
            """, "1", "12");
        assertThat(bridges).containsExactly("gpon-1-12-501-100", "gpon-1-12-502-200");
    }

    @Test
    void showsOnlyTheSelectedOnuBridgeConfigurationWithAllGemPorts() throws IOException {
        String table = """
            VLAN SLAN XLATE-TO Type BRIDGE Physical GTP TD FLAGS State
            100 - Tg - Downlink gpon-1-12-501-100 gpononu/1/12 1 - - UP
            200 - Tg - Downlink gpon-1-12-502-200 gpononu/1/12 1 - - DOWN
            200 - Tg - Downlink gpon-1-127-502-200 gpononu/1/127 1 - - UP
            200 - Tg - Downlink gpon-2-12-502-200 gpononu/2/12 1 - - UP
            """;
        assertThat(DigistarOnuDiscovery.gemPortConfiguration(table, "1", "12")).isEqualTo("""
            GEM Port: 501, 502
            VLAN SLAN XLATE-TO Type BRIDGE Physical GTP TD FLAGS State
            100 - Tg - Downlink gpon-1-12-501-100 gpononu/1/12 1 - - UP
            200 - Tg - Downlink gpon-1-12-502-200 gpononu/1/12 1 - - DOWN
            """.stripTrailing());
        assertThat(DigistarOnuDiscovery.gemPortConfiguration(table, "1", "13"))
            .isEqualTo("Nenhuma bridge GPON configurada para a ONU.");
    }

    @Test
    void confirmsTheManualGemPortOnlyForTheRequestedPositionAndVlan() {
        String table = """
            333 - Tg - Downlink gpon-2-17-527-333 gpononu/2/17 1 - - UP
            333 - Tg - Downlink gpon-2-17-528-333 gpononu/2/18 1 - - UP
            334 - Tg - Downlink gpon-2-17-529-333 gpononu/2/17 1 - - UP
            """;
        assertThat(DigistarOnuDiscovery.hasBridge(table, "2", 17, 333, 527)).isTrue();
        assertThat(DigistarOnuDiscovery.hasBridge(table, "2", 17, 333, 528)).isFalse();
        assertThat(DigistarOnuDiscovery.hasBridge(table, "2", 17, 333, 529)).isFalse();
        assertThat(DigistarOnuDiscovery.hasBridge(table, "2", 17, 333, 52)).isFalse();
    }

    @Test
    void picksTheFirstFreeGemPortOnTheTargetPon() throws IOException {
        assertThat(DigistarOnuDiscovery.freeGemPort("2", """
            VLAN SLAN XLATE-TO Type BRIDGE Physical GTP TD FLAGS State
            100 - Tg - Downlink gpon-1-12-501-100 gpononu/1/12 1 - - UP
            200 - Tg - Downlink gpon-2-12-502-200 gpononu/2/12 1 - - DOWN
            200 - Tg - Downlink gpon-2-13-504-200 gpononu/2/13 1 - - UP
            200 - Tg - Uplink uplink xeth-1 - - - UP
            """)).isEqualTo(501);
    }

    private static String freeIds(int port, int lastFree) {
        return "  === Free ONU IDs for link " + port + " ===\n\n   "
            + IntStream.rangeClosed(1, lastFree).mapToObj(Integer::toString).collect(Collectors.joining(" "));
    }
}
