package br.com.scriptping.vsolution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

class VsolutionOnuDiscoveryTests {
    private static final String HEADER = """
        ONU-ID      LLID    Status    MAC  Address        RTT(TQ) Description    Type        Authflag  Exchange  Auth Mode
        ------      ----    ------    ------------        ------- -----------    ----        --------  --------  ---------
        """;

    @Test
    void collectsAuthenticatedRowsWithConfiguredVlans() throws Exception {
        var config = VsolutionOnuDiscovery.parseConfiguration("""
            interface epon 0/1
            confirm onu mac 02:00:00:00:00:04 onuid 4 auth-mode mac
            onu 4 description Cliente sem estado
            onu 4 profile srv id 90
            onu 4 ctc eth 1 vlan pvid 777 pri 0
            onu 5 profile srv id 90
            onu 6 profile srv id 11
            exit
            profile srv id 90
            modify ctc eth all vlan default 233 tpid 8100
            exit
            interface epon 0/2
            exit
            """);
        var onus = VsolutionOnuDiscovery.merge(config, "0/1", HEADER + """
            EPON0/1:5   20     online    02:00:00:00:00:05    804     Loja Norte      1GE    Auth      Idle        MAC
            EPON0/1:6   -      offline   02:00:00:00:00:06    -       N/A             1GE    Auth      Idle        MAC
            """);
        assertThat(config.ports()).containsExactly("0/1", "0/2");
        assertThat(onus).hasSize(2);
        assertThat(onus.get(0).index()).isEqualTo("0/1:5");
        assertThat(onus.get(0).description()).isEqualTo("Loja Norte");
        assertThat(onus.get(0).operationalState()).isEqualTo("UP");
        assertThat(onus.get(0).vlan()).isEqualTo("233");
        assertThat(onus.get(1).operationalState()).isEqualTo("DOWN");
        assertThat(onus.get(1).vlan()).isNull();
        assertThat(VsolutionOnuDiscovery.merge(config, "0/2", HEADER)).isEmpty();
        assertThatThrownBy(() -> VsolutionOnuDiscovery.merge(config, "0/2", "% Unknown command."))
            .isInstanceOf(IOException.class);
    }

    @Test
    void retainsOfflineUnauthOnuOnlyWhenItsMacIsConfirmedAtThatPosition() throws Exception {
        var config = VsolutionOnuDiscovery.parseConfiguration("""
            interface epon 0/1
            confirm onu mac 70:CD:91:82:B1:E4 onuid 32 auth-mode mac
            confirm onu mac 02:00:00:00:00:35 onuid 35 auth-mode mac
            interface epon 0/1
            onu 32 description mauro.menin.5816
            onu 32 profile srv id 233
            onu mac-auth add 02:00:00:00:00:34
            exit
            profile srv id 233
            modify ctc eth all vlan default 233 tpid 8100
            """);
        var onus = VsolutionOnuDiscovery.merge(config, "0/1", """
            ONU-ID      LLID   Status    MAC  Address         RTT(TQ) Description     Type                Authflag  Exchange    Auth Mode    Loid/Pwd
            EPON0/1:32  -1     offline   70:cd:91:82:b1:e4    529     mauro.menin.58161GE                 Unauth    Idle        MAC
            EPON0/1:33  -1     offline   70:cd:91:82:b1:e4    0       N/A             N/A                 Unauth    Idle        MAC
            EPON0/1:34  -1     offline   02:00:00:00:00:34    0       N/A             N/A                 Unauth    Idle        MAC
            EPON0/1:35  -1     offline   02:00:00:00:00:36    0       N/A             N/A                 Unauth    Idle        MAC
            """);

        assertThat(onus).hasSize(1);
        var onu = onus.getFirst();
        assertThat(onu.index()).isEqualTo("0/1:32");
        assertThat(onu.operationalState()).isEqualTo("DOWN");
        assertThat(onu.description()).isEqualTo("mauro.menin.5816");
        assertThat(onu.vlan()).isEqualTo("233");
    }

    @Test
    void scansOnlyOnusWithExplicitMacModeAtTheSamePosition() throws IOException {
        var config = VsolutionOnuDiscovery.parseScanConfiguration("""
            interface epon 0/1
            confirm onu mac 00:19:46:16:9c:40 onuid 8
            confirm onu mac e0:67:b3:b7:e4:26 onuid 9 auth-mode mac
            confirm onu mac 02:00:00:00:00:10 onuid 10 auth-mode mac extra
            confirm onu mac 02:00:00:00:00:11 onuid 11 auth-mode mac
            """);
        var onus = VsolutionOnuDiscovery.scanPort(config, "0/1", HEADER + """
            EPON0/1:8   8      online    00:19:46:16:9c:40    804     N/A             1GE    Auth      Idle        MAC
            EPON0/1:9   -      offline   e0:67:b3:b7:e4:26    0       N/A             1GE    Unauth    Idle        MAC
            EPON0/1:10  10     online    02:00:00:00:00:10    804     N/A             1GE    Auth      Idle        MAC
            EPON0/1:11  11     online    02:00:00:00:00:12    804     N/A             1GE    Auth      Idle        MAC
            """);

        assertThat(onus).extracting(br.com.scriptping.fiber.ScannedOnu::number).containsExactly("9");
        assertThat(onus.getFirst().operationalState()).isEqualTo("DOWN");
    }

    @Test
    void usesTheAuthorizedOnuIdForTheMacInsteadOfItsLlid() throws Exception {
        String output = HEADER + """
            EPON0/1:1   12     online    e0:67:b3:01:77:60    2679    5477            1GE+1FE    Auth      Idle    MAC
            EPON0/1:23  -1     offline   e0:67:b3:01:77:61    0       N/A             N/A        Unauth    Idle    None
            EPON0/1:24  16     online    78:5c:72:13:eb:6f    1779    ari.camillo.58331GE        Auth      Idle    MAC
            """;
        var config = VsolutionOnuDiscovery.parseConfiguration("interface epon 0/1");
        assertThat(VsolutionOnuDiscovery.merge(config, "0/1", output))
            .extracting(br.com.scriptping.fiber.ScannedOnu::number).containsExactly("1", "24");
        assertThat(VsolutionOnuDiscovery.authorizedNumber("0/1", "E0:67:B3:01:77:60", output)).isEqualTo("1");
        assertThat(VsolutionOnuDiscovery.authorizedNumber("0/1", "e0:67:b3:01:77:61", output)).isNull();
        assertThat(VsolutionOnuDiscovery.authorizedNumber("0/1", "78:5c:72:13:eb:6f", output)).isEqualTo("24");
        assertThatThrownBy(() -> VsolutionOnuDiscovery.authorizedNumber("0/1", "e0:67:b3:01:77:60", output
            + "EPON0/1:25  -1 offline e0:67:b3:01:77:60 0 N/A   N/A   Unauth Idle None\n"))
            .isInstanceOf(IOException.class);
    }

    @Test
    void separatesDescriptionsThatFillTheFixedWidthColumn() throws IOException {
        String output = """
            ONU-ID      LLID   Status    MAC  Address         RTT(TQ) Description     Type                Authflag  Exchange    Auth Mode    Loid/Pwd
            EPON0/1:1   3      online    02:00:00:00:00:01    316     1271            1GE+2POTS           Auth      Idle        MAC
            EPON0/1:3   17     online    02:00:00:00:00:03    473     cliente.rede.1231GE                 Auth      Idle        MAC
            EPON0/1:10  24     online    02:00:00:00:00:10    293     Cliente Fibra 101GE                 Auth      Idle        MAC
            """;
        var config = VsolutionOnuDiscovery.parseConfiguration("interface epon 0/1");

        assertThat(VsolutionOnuDiscovery.merge(config, "0/1", output))
            .extracting(br.com.scriptping.fiber.ScannedOnu::description)
            .containsExactly("1271", "cliente.rede.123", "Cliente Fibra 10");
        assertThat(VsolutionOnuDiscovery.authorizedNumber("0/1", "02:00:00:00:00:10", output)).isEqualTo("10");
    }

    @Test
    void confirmsDescriptionAndBothVlanCommandsOnlyOnTheSelectedPonAndOnu() {
        var expected = List.of("onu 15 description 47", "onu 15 ctc eth 1 vlan mode tag",
            "onu 15 ctc eth 1 vlan pvid 230 pri 0");
        String running = """
            interface epon 0/1
              onu 14 ctc eth 1 vlan pvid 230 pri 0
              onu 14 ctc eth 1 vlan mode tag
              onu 15 description 47
              onu 15 profile srv id 230
            exit
            interface epon 0/2
              onu 15 description 47
              onu 15 ctc eth 1 vlan pvid 230 pri 0
              onu 15 ctc eth 1 vlan mode tag
            exit
            """;
        assertThat(VsolutionOnuDiscovery.hasPonConfiguration(running, "0/1", expected)).isFalse();
        assertThat(VsolutionOnuDiscovery.hasPonConfiguration(running, "0/2", expected)).isTrue();
    }

    @Test
    void readsRxInDbmInsteadOfTxOrMilliwatts() {
        assertThat(VsolutionOnuDiscovery.rx("""
            TX Power            : 2.12 mW (3.26 dBm)
            RX Power            : 0.02 mW (-17.64 dBm)
            """)).isEqualByComparingTo("-17.64");
        assertThat(VsolutionOnuDiscovery.rx("% Unknown command.")).isNull();
    }
}
