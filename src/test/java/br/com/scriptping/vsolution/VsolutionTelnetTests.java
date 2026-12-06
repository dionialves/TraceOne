package br.com.scriptping.vsolution;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import br.com.scriptping.equipment.EquipmentProvider.Connection;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.SocketFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class VsolutionTelnetTests {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void capturesOnlyAConfigurationThatReturnsToThePrompt(boolean complete) throws Exception {
        var transcript = new ByteArrayOutputStream();
        transcript.write(new byte[]{(byte) 255, (byte) 251, 1});
        transcript.write(("Username: Password: \r\nOLT_Exemplo>Password: \r\nOLT_Exemplo#"
            + "\r\nOLT_Exemplo(config)#show running-config\r\nCurrent configuration:\r\n"
            + "!\r\nhostname OLT_Exemplo\r\n"
            + (complete ? "--More--!\r\nOLT_Exemplo(config)#" : "")).getBytes(StandardCharsets.UTF_8));
        var sent = new ByteArrayOutputStream();
        var socket = mock(Socket.class);
        var sockets = mock(SocketFactory.class);
        when(sockets.createSocket()).thenReturn(socket);
        when(socket.getInputStream()).thenReturn(new ByteArrayInputStream(transcript.toByteArray()));
        when(socket.getOutputStream()).thenReturn(sent);

        var connection = new Connection("operator", "login-secret", 2323);
        var connected = new AtomicBoolean();
        var provider = new VsolutionTelnet(sockets);
        String address = "127.0.0.1";
        if (complete) {
            byte[] result = provider.backup(address, connection, () -> connected.set(true), 3);
            assertEquals("!\nhostname OLT_Exemplo\n!\n", new String(result, StandardCharsets.UTF_8));
        } else {
            assertThrows(EOFException.class, () -> provider.backup(address, connection, () -> connected.set(true), 3));
        }
        byte[] writes = sent.toByteArray();
        assertArrayEquals(new byte[]{(byte) 255, (byte) 253, 1}, Arrays.copyOf(writes, 3));
        assertEquals("operator\r\nlogin-secret\r\nenable\r\nlogin-secret\r\nconfigure terminal\r\nshow running-config\r\n"
            + (complete ? " " : ""), new String(writes, 3, writes.length - 3, StandardCharsets.UTF_8));
        assertTrue(connected.get());
        verify(socket).connect(new InetSocketAddress(address, 2323), 3000);
        verify(socket).close();
    }
}
