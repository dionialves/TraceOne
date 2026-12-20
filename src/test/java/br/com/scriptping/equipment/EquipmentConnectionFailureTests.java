package br.com.scriptping.equipment;

import java.net.*;
import java.io.EOFException;
import javax.net.ssl.SSLHandshakeException;
import com.jcraft.jsch.JSchException;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class EquipmentConnectionFailureTests {
    @Test void categorizesTransportErrorsWithoutExposingDeviceResponses() {
        assertThat(EquipmentConnectionFailure.transportReason(new SocketTimeoutException("private data")))
            .contains("timeout").doesNotContain("private data");
        assertThat(EquipmentConnectionFailure.transportReason(new ConnectException("Connection refused")))
            .contains("Conexão recusada");
        assertThat(EquipmentConnectionFailure.transportReason(new NoRouteToHostException()))
            .contains("inacessível");
        assertThat(EquipmentConnectionFailure.transportReason(new SSLHandshakeException("private data")))
            .contains("TLS").doesNotContain("private data");
        assertThat(EquipmentConnectionFailure.transportReason(new EOFException()))
            .contains("encerrada");
        assertThat(EquipmentConnectionFailure.transportReason(new JSchException("Auth fail for methods 'password'")))
            .contains("Autenticação SSH rejeitada").doesNotContain("'password'");
        assertThat(EquipmentConnectionFailure.reason(new IllegalStateException("password=secret")))
            .contains("IllegalStateException").doesNotContain("secret");
    }
}
