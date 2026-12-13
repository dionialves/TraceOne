package br.com.scriptping.vsolution;

import br.com.scriptping.equipment.EquipmentProvider;
import br.com.scriptping.zabbix.Host;
import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import javax.net.SocketFactory;
import org.springframework.stereotype.Component;

@Component
public class VsolutionTelnet implements EquipmentProvider {
    public static final String MANUFACTURER = "V-Solution";
    private static final Pattern LOGIN = Pattern.compile("(?i)^[ \\t]*(?:enter )?(?:user\\s*name|login):[ \\t]*$");
    private static final Pattern PASSWORD = Pattern.compile("(?i)^[ \\t]*(?:enter )?password:[ \\t]*$");
    private static final Pattern PROMPT = Pattern.compile("^[ \\t]*[\\w.-]+(?:\\(config\\))?[>#][ \\t]*$");
    private static final Pattern MORE = Pattern.compile("(?i)^[ \\t]*--[ \\t]*more[ \\t]*--");
    private static final int MAX_OUTPUT = 16 * 1024 * 1024;

    private final SocketFactory sockets;

    public VsolutionTelnet() {
        this(SocketFactory.getDefault());
    }

    VsolutionTelnet(SocketFactory sockets) {
        this.sockets = sockets;
    }

    @Override public String manufacturer() { return MANUFACTURER; }
    @Override public Set<String> capabilities() { return Set.of(); }

    @Override
    public Snapshot read(Host host, String section, String selectedInterface) {
        throw new UnsupportedOperationException("As interfaces da V-Solution são consultadas pelo escaneamento do IPAM.");
    }

    @Override
    public void testConnection(Host host, Connection connection) {
        try (var session = new Session(sockets.createSocket(), host.ip(), connection.port(), 15)) {
            session.enterConfiguration(connection);
        } catch (IOException ex) {
            throw new IllegalStateException("Falha ao validar o acesso Telnet e o modo de configuração da V-Solution.", ex);
        }
    }

    public byte[] backup(String address, Connection connection, Runnable connected, int timeoutSeconds) throws IOException {
        return (runningConfiguration(address, connection, connected, timeoutSeconds) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    public String runningConfiguration(String address, Connection connection, Runnable connected, int timeoutSeconds) throws IOException {
        try (var session = new Session(sockets.createSocket(), address, connection.port(), timeoutSeconds)) {
            String prompt = session.enterConfiguration(connection);
            connected.run();
            return configuration(session.command("show running-config", prompt));
        }
    }

    Session open(String address, Connection connection, int timeoutSeconds) throws IOException {
        return new Session(sockets.createSocket(), address, connection.port(), timeoutSeconds);
    }

    static String configuration(String configuration) throws IOException {
        int header = configuration.indexOf("Current configuration:");
        if (header < 0) throw new IOException("A V-Solution não retornou o cabeçalho da configuração ativa.");
        String content = configuration.substring(header + "Current configuration:".length()).strip();
        if (!content.startsWith("!") || !content.endsWith("!")
            || content.lines().noneMatch(line -> line.startsWith("hostname "))) {
            throw new IOException("A V-Solution retornou uma configuração incompleta.");
        }
        return content;
    }

    private record Reply(String output, String prompt) {}

    static final class Session implements AutoCloseable {
        private final Socket socket;
        private final InputStream input;
        private final OutputStream output;
        private final int timeoutSeconds;

        private java.util.function.Consumer<String> commandLog = command -> {};

        Session(Socket socket, String address, int port, int timeoutSeconds) throws IOException {
            this.socket = socket;
            this.timeoutSeconds = timeoutSeconds;
            try {
                socket.connect(new InetSocketAddress(address, port), Math.min(timeoutSeconds, 10) * 1000);
                input = new BufferedInputStream(socket.getInputStream());
                output = socket.getOutputStream();
            } catch (IOException | RuntimeException ex) {
                socket.close();
                throw ex;
            }
        }

        String enterConfiguration(Connection credentials) throws IOException {
            String prompt = readUntil(LOGIN, PASSWORD).prompt();
            if (LOGIN.matcher(prompt).find()) {
                sendLine(credentials.login());
                readUntil(PASSWORD);
            }
            sendLine(credentials.password());
            prompt = readUntil(PROMPT, LOGIN, PASSWORD).prompt();
            if (!PROMPT.matcher(prompt).matches()) throw new IOException("Login Telnet rejeitado pela V-Solution.");
            if (prompt.endsWith(">")) {
                commandLog.accept("enable");
                sendLine("enable");
                prompt = readUntil(PROMPT, PASSWORD).prompt();
                if (PASSWORD.matcher(prompt).find()) {
                    sendLine(credentials.password());
                    prompt = readUntil(PROMPT, PASSWORD).prompt();
                }
            }
            if (!prompt.endsWith("#")) throw new IOException("A V-Solution não concedeu acesso ao modo privilegiado.");
            if (prompt.endsWith("(config)#")) return prompt;
            commandLog.accept("configure terminal");
            sendLine("configure terminal");
            String configPrompt = readUntil(PROMPT).prompt();
            if (!configPrompt.endsWith("(config)#")) {
                throw new IOException("A V-Solution não abriu o modo de configuração.");
            }
            return configPrompt;
        }

        void logCommands(java.util.function.Consumer<String> progress) {
            commandLog = command -> progress.accept("# " + command);
        }

        String command(String command, String expectedPrompt) throws IOException {
            return command(command, expectedPrompt, timeoutSeconds);
        }

        String command(String command, String expectedPrompt, int timeout) throws IOException {
            return command(command, expectedPrompt, timeout, true);
        }

        String command(String command, String expectedPrompt, int timeout, boolean log) throws IOException {
            if (log) commandLog.accept(command);
            sendLine(command);
            return readUntil(timeout, Pattern.compile("^[ \\t]*" + Pattern.quote(expectedPrompt) + "[ \\t]*$")).output();
        }

        private void sendLine(String value) throws IOException {
            if (value == null || value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0 || value.indexOf(0) >= 0) {
                throw new IOException("Valor inválido para a sessão Telnet.");
            }
            output.write((value + "\r\n").getBytes(StandardCharsets.UTF_8));
            output.flush();
        }

        private Reply readUntil(Pattern... endings) throws IOException {
            return readUntil(timeoutSeconds, endings);
        }

        private Reply readUntil(int timeout, Pattern... endings) throws IOException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout);
            var response = new java.io.ByteArrayOutputStream();
            var line = new StringBuilder();
            for (int count = 0; count < MAX_OUTPUT; count++) {
                int value = readByte(deadline);
                if (value == 255) {
                    value = negotiate(deadline);
                    if (value < 0) continue;
                }
                if (value == 0 || value == '\r') continue;
                if (value == '\n') {
                    response.write(line.toString().getBytes(StandardCharsets.ISO_8859_1));
                    response.write('\n');
                    line.setLength(0);
                    continue;
                }
                if (value == '\b') {
                    if (!line.isEmpty()) line.setLength(line.length() - 1);
                    continue;
                }
                line.append((char) value);
                if (line.length() > 8192) throw new IOException("Linha Telnet acima do limite.");
                if (value != '#' && value != '>' && value != ':' && value != '-') continue;
                if (MORE.matcher(line).matches()) {
                    output.write(' ');
                    output.flush();
                    line.setLength(0);
                    continue;
                }
                for (Pattern ending : endings) {
                    if (ending.matcher(line).find()) {
                        return new Reply(response.toString(StandardCharsets.UTF_8), line.toString().strip());
                    }
                }
            }
            throw new IOException("Resposta Telnet acima do limite.");
        }

        private int negotiate(long deadline) throws IOException {
            int command = readByte(deadline);
            if (command == 255) return command;
            if (command == 250) {
                while (readByte(deadline) != 255 || readByte(deadline) != 240) {
                    // Skip Telnet subnegotiation through IAC SE.
                }
            } else if (command >= 251 && command <= 254) {
                int option = readByte(deadline);
                if (command == 251 || command == 253) {
                    boolean supportedRemote = option == 1 || option == 3;
                    int reply = command == 253 ? 252 : supportedRemote ? 253 : 254;
                    output.write(new byte[]{(byte) 255, (byte) reply, (byte) option});
                    output.flush();
                }
            }
            return -1;
        }

        private int readByte(long deadline) throws IOException {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new SocketTimeoutException("Tempo limite aguardando a V-Solution.");
            if (input.available() == 0) {
                socket.setSoTimeout((int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
            }
            int value = input.read();
            if (value < 0) throw new EOFException("Sessão Telnet encerrada antes do prompt esperado.");
            return value;
        }

        @Override public void close() throws IOException { socket.close(); }
    }
}
