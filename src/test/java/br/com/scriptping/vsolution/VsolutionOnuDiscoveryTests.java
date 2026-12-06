package br.com.scriptping.vsolution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import org.junit.jupiter.api.Test;

class VsolutionOnuDiscoveryTests {
    private static final String HEADER = """
        ONU-ID      LLID    Status    MAC  Address        RTT(TQ) Description    Type        Authflag  Exchange  Auth Mode
        ------      ----    ------    ------------        ------- -----------    ----        --------  --------  ---------
        """;

    @Test
    void mergesAuthenticatedRowsWithConfiguredOnusAndRealVlans() throws Exception {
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
        assertThat(onus).hasSize(3);
        assertThat(onus.get(0).index()).isEqualTo("0/1:5");
        assertThat(onus.get(0).description()).isEqualTo("Loja Norte");
        assertThat(onus.get(0).operationalState()).isEqualTo("UP");
        assertThat(onus.get(0).vlan()).isEqualTo("233");
        assertThat(onus.get(1).operationalState()).isEqualTo("DOWN");
        assertThat(onus.get(1).vlan()).isNull();
        assertThat(onus.get(2).description()).isEqualTo("Cliente sem estado");
        assertThat(onus.get(2).operationalState()).isNull();
        assertThat(onus.get(2).vlan()).isEqualTo("777");
        assertThat(VsolutionOnuDiscovery.merge(config, "0/2", HEADER)).isEmpty();
        assertThatThrownBy(() -> VsolutionOnuDiscovery.merge(config, "0/2", "% Unknown command."))
            .isInstanceOf(IOException.class);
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
