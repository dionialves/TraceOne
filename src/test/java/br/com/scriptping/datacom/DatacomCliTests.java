package br.com.scriptping.datacom;

import com.jcraft.jsch.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DatacomCliTests {
    static class Input extends InputStream {
        final Queue<Integer> bytes = new ArrayDeque<>();
        void feed(String text) { for (byte b : text.getBytes(StandardCharsets.UTF_8)) bytes.add(b & 255); }
        public int available() { return bytes.size(); }
        public int read() { return bytes.isEmpty() ? -1 : bytes.remove(); }
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = { false, true })
    void authorizesOnuInTheRequestedOrderAndCommitsLast(boolean automaticServicePort) throws Exception {
        var session = mock(Session.class);
        var channel = mock(ChannelShell.class);
        var input = new Input();
        var replies = new LinkedHashMap<String, String>();
        String config = "OLT-42(config)# ";
        String gpon = "OLT-42(config-gpon-1/1/1)# ";
        String onu = "OLT-42(config-gpon-onu-39)# ";
        Integer servicePort = automaticServicePort ? null : 108;
        String service = "gpon 1/1/1 onu 39 gem 1 match vlan vlan-id 259 action vlan replace vlan-id 259 description pppoe-cliente.39";
        replies.put("config exclusive", config);
        replies.put("interface gpon 1/1/1", gpon);
        replies.put("onu 39", onu);
        replies.put("name \"cliente.39\"", onu);
        replies.put("serial-number DACMED65DF32", onu);
        String ethernet = "OLT-42(config-gpon-onu-ethernet-1)# ";
        replies.put("ethernet 1", ethernet);
        replies.put("native vlan vlan-id 259", ethernet);
        replies.put("line-profile PPPoE-Simples", onu);
        replies.put("snmp profile ONUs_Monitoring", onu);
        String servicePrompt = "OLT-42(config-service-port-108)# ";
        if (automaticServicePort) {
            replies.put("service-port new", servicePrompt);
            replies.put(service, servicePrompt);
        } else {
            replies.put("service-port 108 " + service, config);
        }
        var commands = new ArrayList<String>();
        input.feed("OLT-42# ");
        when(session.openChannel("shell")).thenReturn(channel);
        when(channel.getInputStream()).thenReturn(input);
        when(channel.getOutputStream()).thenReturn(new OutputStream() {
            @Override public void write(int value) {}
            @Override public void write(byte[] bytes, int offset, int length) {
                String command = new String(bytes, offset, length, StandardCharsets.UTF_8).strip();
                String reply = switch (command) {
                    case "commit" -> "Commit complete.\r\n" + (automaticServicePort ? servicePrompt : config);
                    default -> replies.get(command);
                };
                assertThat(reply).as(command).isNotNull();
                commands.add(command);
                input.feed(command + "\r\n" + reply);
            }
        });
        try (var cli = new DatacomCli(session)) {
            cli.beginOnuChange();
            cli.authorizeOnu("1/1/1", 39, "cliente.39", "DACMED65DF32", 259, servicePort);
        }
        var expected = new ArrayList<>(replies.keySet());
        expected.add("commit");
        assertThat(commands).containsExactlyElementsOf(expected);
    }

    @Test
    void checksAllOnusUsesTopBetweenPonsAndCommitsInTheLastOnuContext() throws Exception {
        var session = mock(Session.class);
        var channel = mock(ChannelShell.class);
        var input = new Input();
        String operational = "OLT-42# ";
        String config = "OLT-42(config)# ";
        String firstPon = "OLT-42(config-gpon-1/1/1)# ";
        String secondPon = "OLT-42(config-gpon-1/1/2)# ";
        String lastOnu = "OLT-42(config-gpon-onu-26)# ";
        String serial = "DACMED65DF32";
        String check23 = "show interface gpon 1/1/1 onu 23 | nomore";
        String check24 = "show interface gpon 1/1/1 onu 24 | nomore";
        String check25 = "show interface gpon 1/1/1 onu 25 | nomore";
        String check26 = "show interface gpon 1/1/2 onu 26 | nomore";
        String detail = "Serial Number : " + serial + "\r\n";
        var replies = new ArrayDeque<>(List.of(
            Map.entry(check23, detail + operational),
            Map.entry(check24, "% Error: ONU 24 does not exist.\r\n" + operational),
            Map.entry(check25, detail + operational),
            Map.entry(check26, detail + operational),
            Map.entry("config exclusive", config),
            Map.entry("interface gpon 1/1/1", firstPon),
            Map.entry("onu 23", "OLT-42(config-gpon-onu-23)# "),
            Map.entry("name \"cliente.23\"", "OLT-42(config-gpon-onu-23)# "),
            Map.entry("exit", firstPon),
            Map.entry("onu 25", "OLT-42(config-gpon-onu-25)# "),
            Map.entry("name \"cliente.25\"", "OLT-42(config-gpon-onu-25)# "),
            Map.entry("top", config),
            Map.entry("interface gpon 1/1/2", secondPon),
            Map.entry("onu 26", lastOnu),
            Map.entry("name \"cliente.26\"", lastOnu),
            Map.entry("commit", "Commit complete.\r\n" + lastOnu),
            Map.entry("do " + check23, detail + "Name : cliente.23\r\n" + lastOnu),
            Map.entry("do " + check25, detail + "Name : cliente.25\r\n" + lastOnu),
            Map.entry("do " + check26, detail + "Name : cliente.26\r\n" + lastOnu)
        ));
        input.feed(operational);
        when(session.openChannel("shell")).thenReturn(channel);
        when(channel.getInputStream()).thenReturn(input);
        when(channel.getOutputStream()).thenReturn(new OutputStream() {
            @Override public void write(int value) {}
            @Override public void write(byte[] bytes, int offset, int length) {
                String command = new String(bytes, offset, length, StandardCharsets.UTF_8).strip();
                var reply = replies.removeFirst();
                assertThat(command).isEqualTo(reply.getKey());
                input.feed(command + "\r\n" + reply.getValue());
            }
        });
        var changes = List.of(
            new DatacomOnuDiscovery.DescriptionChange(23, "1/1/1", "23", serial, null, "cliente.23"),
            new DatacomOnuDiscovery.DescriptionChange(24, "1/1/1", "24", serial, null, "cliente.24"),
            new DatacomOnuDiscovery.DescriptionChange(25, "1/1/1", "25", serial, null, "cliente.25"),
            new DatacomOnuDiscovery.DescriptionChange(26, "1/1/2", "26", serial, null, "cliente.26")
        );
        var results = new LinkedHashMap<Long, String>();
        try (var cli = new DatacomCli(session)) {
            DatacomOnuDiscovery.changeDescriptions(cli, changes, results::put);
        }
        assertThat(replies).isEmpty();
        assertThat(results.keySet()).containsExactly(24L, 23L, 25L, 26L);
        assertThat(results.get(24L)).isEqualTo("ONU não encontrada na OLT.");
        assertThat(results.get(23L)).isNull();
        assertThat(results.get(25L)).isNull();
        assertThat(results.get(26L)).isNull();
        verify(session).openChannel("shell");
    }

    @Test void handlesPromptEchoAnsiAndCommandErrorsAndClosesTheShell() throws Exception {
        var session = mock(Session.class); var channel = mock(ChannelShell.class); var input = new Input();
        input.feed("Welcome\r\n\u001b[32mOLT-42#\u001b[0m ");
        when(session.openChannel("shell")).thenReturn(channel); when(channel.getInputStream()).thenReturn(input);
        when(channel.getOutputStream()).thenReturn(new OutputStream() {
            public void write(int b) { }
            public void write(byte[] bytes, int off, int len) {
                String command = new String(bytes, off, len, StandardCharsets.UTF_8).strip();
                input.feed(command + "\r\n" + (command.startsWith("show platform") ? "DM4612" : "syntax error: unknown element") + "\r\nOLT-42# ");
            }
        });
        var clock = new java.util.concurrent.atomic.AtomicLong();
        try (var cli = new DatacomCli(session, clock::get)) {
            assertThat(cli.command("show platform")).isEqualTo("DM4612");
            clock.set(120_000_000_000L); // A persistent shell remains usable after its first minute.
            assertThatThrownBy(() -> cli.command("show firmware")).isInstanceOf(DatacomCli.CommandRejectedException.class);
            assertThat(cli.command("show platform")).isEqualTo("DM4612");
            assertThatThrownBy(() -> cli.command("reboot")).isInstanceOf(IllegalArgumentException.class);
        }
        verify(channel).disconnect();
    }

    @Test
    void waitsForAnOltExportPastTheOrdinaryCommandDeadline() throws Exception {
        var session = mock(Session.class);
        var channel = mock(ChannelShell.class);
        var input = new Input();
        var readsAfterExport = new java.util.concurrent.atomic.AtomicInteger();
        input.feed("OLT-42# ");
        when(session.openChannel("shell")).thenReturn(channel);
        when(channel.getInputStream()).thenReturn(input);
        when(channel.getOutputStream()).thenReturn(new OutputStream() {
            @Override public void write(int value) {}
            @Override public void write(byte[] bytes, int offset, int length) {
                readsAfterExport.set(1);
            }
        });
        try (var cli = new DatacomCli(session, () -> {
            if (readsAfterExport.get() == 0) return 0;
            if (readsAfterExport.getAndIncrement() == 2) {
                input.feed("show running-config | nomore\r\ninterface gpon 1/1/1\r\nOLT-42# ");
                return 30_000_000_000L;
            }
            return 0;
        })) {
            assertThat(cli.backupConfiguration(120)).isEqualTo("interface gpon 1/1/1");
        }
    }
    @Test
    void keepsReadingServicePortsWhileOutputArrivesWithinTheIdleWindow() throws Exception {
        var session = mock(Session.class);
        var channel = mock(ChannelShell.class);
        var input = new Input();
        var clock = new java.util.concurrent.atomic.AtomicLong(-1);
        input.feed("OLT-42# ");
        when(session.getTimeout()).thenReturn(10_000);
        when(session.openChannel("shell")).thenReturn(channel);
        when(channel.getInputStream()).thenReturn(input);
        when(channel.getOutputStream()).thenReturn(new OutputStream() {
            @Override public void write(int value) {}
            @Override public void write(byte[] bytes, int offset, int length) {
                clock.set(0);
            }
        });

        try (var cli = new DatacomCli(session, () -> {
            if (clock.get() < 0) return 0;
            long seconds = clock.getAndAdd(5);
            if (seconds == 15) input.feed("service-port 1\r\n");
            if (seconds >= 35 && seconds <= 115 && (seconds - 35) % 20 == 0) input.feed("progress\r\n");
            if (seconds == 135) input.feed("service-port 2\r\nOLT-42# ");
            return seconds * 1_000_000_000L;
        })) {
            assertThat(cli.command("show running-config service-port")).isEqualTo("service-port 1\n" + "progress\n".repeat(5) + "service-port 2");
        }
        var socketTimeouts = inOrder(session);
        socketTimeouts.verify(session).setTimeout(120_000);
        socketTimeouts.verify(session).setTimeout(10_000);
    }
}
