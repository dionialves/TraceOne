package br.com.scriptping.digistar;

import com.jcraft.jsch.ChannelShell;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Session;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** Interactive Digistar CLI for interface discovery and configuration backup. */
public final class DigistarCli {
    private static final Pattern USER = Pattern.compile("(?s).*[^\\s]>\\s*$");
    private static final Pattern PRIVILEGED = Pattern.compile("(?s).*[^\\s]#\\s*$");
    private static final Pattern PASSWORD = Pattern.compile("(?s).*Enter the programming password:?\\s*$");
    private static final Pattern OPERATIONAL = Pattern.compile("(?s)(?:.*\\n)?\\h*[\\p{L}\\p{N}_.:@/-]+[>#]\\s*$");
    private static final Pattern ANSI = Pattern.compile("\\x1B\\[[0-?]*[ -/]*[@-~]|\\x1B\\][^\\x07\\x1B]*(?:\\x07|\\x1B\\\\)");

    public static final class InterfaceReadException extends IOException {
        private InterfaceReadException(String message, Exception cause) { super(message, cause); }
    }

    public static final class AuthenticationRejected extends IOException {
        AuthenticationRejected() { super("Senha de programação rejeitada pela Digistar."); }
    }

    private DigistarCli() {}

    static final Pattern BRIDGE_NAME = Pattern.compile("gpon-[0-9]{1,3}-[0-9]{1,3}-[0-9]+-[0-9]+");

    private static final Pattern OLT_QUERY = Pattern.compile(
        "port status|bridge show|olt show all|show version|onu show(?:all)? [0-9]{1,3}|onu status [0-9]{1,3}/[0-9]{1,3}");

    public static final class OltShell implements AutoCloseable {
        private final ChannelShell channel;
        private final java.io.InputStream input;
        private final java.io.OutputStream output;
        private final java.util.function.Consumer<String> progress;
        private Pattern prompt;
        private String label;

        public OltShell(Session session) throws Exception {
            this(session, null);
        }

        public OltShell(Session session, java.util.function.Consumer<String> progress) throws Exception {
            this.progress = progress;
            channel = (ChannelShell) session.openChannel("shell");
            try {
                channel.setPtyType("vt100", 200, 1000, 0, 0);
                input = channel.getInputStream();
                output = channel.getOutputStream();
                channel.connect(5000);
                String greeting = receive(channel, input, OPERATIONAL, 5).stripTrailing();
                label = greeting.substring(greeting.lastIndexOf('\n') + 1).strip();
                prompt = Pattern.compile("(?s)(?:.*\\n)?\\h*" + Pattern.quote(label) + "\\s*$");
                query("terminal length 0");
            } catch (Exception ex) {
                channel.disconnect();
                throw ex;
            }
        }

        public String read(String command) throws Exception {
            if (!OLT_QUERY.matcher(command).matches()) throw new IllegalArgumentException("Consulta OLT inválida.");
            return query(command);
        }

        void deleteOnu(String address, String password) throws Exception {
            if (!address.matches("[0-9]{1,3}/[0-9]{1,3}")) throw new IOException("Posição GPON inválida.");
            enable(password);
            write("onu delete " + address, "remoção da ONU");
        }

        void deleteBridge(String name, String password) throws Exception {
            if (!BRIDGE_NAME.matcher(name).matches()) throw new IOException("Nome de bridge Digistar inválido.");
            enable(password);
            write("bridge delete " + name, "remoção da bridge " + name);
        }

        void setOnu(String address, String serial, String password) throws Exception {
            enable(password);
            write("onu set " + address + " " + serial + " us-fec", "autorização da ONU");
        }

        void addBridge(String port, int number, int gemPort, int vlan, String password) throws Exception {
            enable(password);
            write("bridge add gpon-" + port + " onu " + number + " gem " + gemPort
                + " gtp 1 vlan " + vlan + " br_mode eth 1-2", "configuração da bridge");
        }

        private void enable(String password) throws Exception {
            if (label.endsWith(">")) {
                if (progress != null) progress.accept("# enable");
                send(output, "enable");
                receive(channel, input, PASSWORD, 5);
                if (password == null || password.chars().anyMatch(Character::isISOControl)) {
                    throw new IOException("Senha de programação inválida.");
                }
                send(output, password);
                String greeting = receive(channel, input, PRIVILEGED, 5).stripTrailing();
                label = greeting.substring(greeting.lastIndexOf('\n') + 1).strip();
                prompt = Pattern.compile("(?s)(?:.*\\n)?\\h*" + Pattern.quote(label) + "\\s*$");
            }
        }

        private void write(String command, String operation) throws Exception {
            String reply = query(command);
            if (Pattern.compile("(?im)^\\h*(?:%|error[: ]|failed|invalid|unknown|permission denied)").matcher(reply).find()) {
                throw new IOException("A Digistar rejeitou a " + operation + ".");
            }
        }

        private String query(String command) throws Exception {
            if (progress != null) progress.accept("# " + command);
            send(output, command);
            boolean bridgeTable = command.equals("bridge show");
            String response = receive(channel, input, prompt, bridgeTable ? 30 : 15,
                bridgeTable ? 2 * 1024 * 1024 : 64 * 1024).stripTrailing();
            int promptStart = response.lastIndexOf('\n');
            String body = promptStart < 0 ? "" : response.substring(0, promptStart).strip();
            if (body.equals(command)) return "";
            if (body.startsWith(command + "\n")) return body.substring(command.length()).strip();
            return body;
        }

        @Override public void close() {
            channel.disconnect();
        }
    }

    public static String interfaces(Session session) throws Exception {
        ChannelShell channel = null;
        String step = "abrir o terminal SSH";
        try {
            channel = (ChannelShell) session.openChannel("shell");
            channel.setPtyType("vt100", 160, 48, 0, 0);
            var input = channel.getInputStream();
            var output = channel.getOutputStream();
            channel.connect(5000);
            step = "identificar o prompt inicial";
            String greeting = receive(channel, input, OPERATIONAL, 5).stripTrailing();
            String prompt = greeting.substring(greeting.lastIndexOf('\n') + 1).strip();
            var expected = Pattern.compile("(?s)(?:.*\\n)?\\h*" + Pattern.quote(prompt) + "\\s*$");
            step = "ler a resposta completa de interface show";
            output.write("interface show\r".getBytes(StandardCharsets.UTF_8));
            output.flush();
            return receive(channel, input, expected, 10);
        } catch (IOException | JSchException ex) {
            throw new InterfaceReadException("SSH autenticado na Digistar, mas não foi possível " + step + ".", ex);
        } finally {
            if (channel != null) channel.disconnect();
        }
    }

    public static void dump(Session session, String password, String destination, String filename, int timeoutSeconds) throws Exception {
        if (!destination.matches("[a-zA-Z0-9][a-zA-Z0-9.-]{0,252}") ||
            !filename.matches("traceone-[0-9a-f-]{36}\\.tar") || password.matches("(?s).*[\\r\\n\\p{Cntrl}].*")) {
            throw new IllegalArgumentException("Parâmetros inválidos para a sessão Digistar.");
        }
        var channel = (ChannelShell) session.openChannel("shell");
        try {
            var input = channel.getInputStream();
            var output = channel.getOutputStream();
            channel.connect(5000);
            receive(channel, input, USER, 5);
            send(output, "enable");
            receive(channel, input, PASSWORD, 5);
            send(output, password);
            receive(channel, input, PRIVILEGED, 5);
            send(output, "terminal length 0");
            receive(channel, input, PRIVILEGED, 5);
            send(output, "dump network " + destination + " " + filename);
            receive(channel, input, PRIVILEGED, timeoutSeconds);
        } finally {
            channel.disconnect();
        }
    }

    private static void send(java.io.OutputStream output, String value) throws IOException {
        output.write((value + "\n").getBytes(StandardCharsets.UTF_8));
        output.flush();
    }

    private static String receive(ChannelShell channel, java.io.InputStream input, Pattern prompt, int seconds) throws Exception {
        return receive(channel, input, prompt, seconds, 64 * 1024);
    }

    private static String receive(ChannelShell channel, java.io.InputStream input, Pattern prompt,
                                  int seconds, int maxBytes) throws Exception {
        var result = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[1024];
        long deadline = System.nanoTime() + seconds * 1_000_000_000L;
        while (System.nanoTime() < deadline) {
            while (input.available() > 0) {
                int count = input.read(buffer, 0, Math.min(buffer.length, input.available()));
                if (count < 0) throw new EOFException("Sessão Digistar encerrada.");
                if (result.size() + count > maxBytes) throw new IOException("Resposta Digistar excedeu o limite.");
                result.write(buffer, 0, count);
            }
            String response = ANSI.matcher(result.toString(StandardCharsets.UTF_8)).replaceAll("")
                .replace("\r\n", "\n").replace('\r', '\n');
            if (prompt.matcher(response).matches()) return response;
            if (prompt == PRIVILEGED && PASSWORD.matcher(response).matches()) throw new AuthenticationRejected();
            if (channel.isClosed()) throw new EOFException("Sessão Digistar encerrada.");
            Thread.sleep(25);
        }
        throw new IOException("A Digistar não retornou o prompt esperado em " + seconds + " s.");
    }
}
