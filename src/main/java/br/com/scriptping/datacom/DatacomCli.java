package br.com.scriptping.datacom;

import com.jcraft.jsch.ChannelShell;
import com.jcraft.jsch.Session;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** DmOS operational CLI only; never enters configuration mode. */
public class DatacomCli implements AutoCloseable {
    private static final int COMMAND_TIMEOUT_SECONDS = 10;
    private static final int CONFIG_IDLE_TIMEOUT_SECONDS = 30;
    private static final int CONFIG_TOTAL_TIMEOUT_SECONDS = 120;
    private static final Set<String> COMMANDS = Set.of("show platform", "show firmware", "show system cpu",
        "show system memory", "show system uptime", "show interface link",
        "show interface gpon brief", "show interface transceivers gpon status", "show running-config service-port", "show ip interface vrf all brief", "show ip interface brief", "show ipv6 interface brief");
    static final String PORT = "(?:gigabit-ethernet|ten-gigabit-ethernet|twenty-five-gigabit-ethernet|twenty-five-g-ethernet|forty-gigabit-ethernet|fifty-gigabit-ethernet|hundred-gigabit-ethernet|two-hundred-gigabit-ethernet|four-hundred-gigabit-ethernet|gpon|xgs-pon) [0-9]{1,3}/[0-9]{1,3}/[0-9]{1,3}";
    private static final Pattern PORT_COMMAND = Pattern.compile("show interface " + PORT + "(?: statistics)?");
    private static final Pattern ONU_COMMAND = Pattern.compile(
        "(?:show running-config interface gpon [0-9]{1,3}(?:/[0-9]{1,3}){2}"
            + "|show interface gpon [0-9]{1,3}(?:/[0-9]{1,3}){2} onu [0-9]{1,4}(?: optical-info)?)");
    private final Session session;
    private final ChannelShell channel;
    private final InputStream input;
    private final OutputStream output;
    private final String prompt;
    private final java.util.function.LongSupplier clock;

    public DatacomCli(Session session) throws Exception { this(session, System::nanoTime); }
    DatacomCli(Session session, java.util.function.LongSupplier clock) throws Exception {
        this.session = session;
        this.clock = clock;
        channel = (ChannelShell) session.openChannel("shell");
        channel.setPtyType("vt100", 240, 48, 0, 0);
        input = channel.getInputStream(); output = channel.getOutputStream();
        try {
            channel.connect(10000);
            String greeting = receive(null, "prompt inicial", COMMAND_TIMEOUT_SECONDS, COMMAND_TIMEOUT_SECONDS);
            prompt = greeting.substring(greeting.lastIndexOf('\n') + 1).trim();
        } catch (Exception ex) { channel.disconnect(); throw ex; }
    }
    static boolean allowed(String command) { return COMMANDS.contains(command) || PORT_COMMAND.matcher(command).matches() || ONU_COMMAND.matcher(command).matches(); }
    public String command(String command) throws Exception {
        if (!allowed(command)) throw new IllegalArgumentException("Unsupported DmOS command");
        if (!command.startsWith("show running-config ")) {
            return readCommand(command, COMMAND_TIMEOUT_SECONDS, COMMAND_TIMEOUT_SECONDS);
        }
        int previousTimeout = session.getTimeout();
        session.setTimeout((int) TimeUnit.SECONDS.toMillis(CONFIG_TOTAL_TIMEOUT_SECONDS));
        try {
            return readCommand(command, CONFIG_IDLE_TIMEOUT_SECONDS, CONFIG_TOTAL_TIMEOUT_SECONDS);
        } finally {
            session.setTimeout(previousTimeout);
        }
    }
    public String backupConfiguration(int timeoutSeconds) throws Exception {
        return readCommand("show running-config", timeoutSeconds, timeoutSeconds);
    }
    private String readCommand(String command, int idleSeconds, int totalSeconds) throws Exception {
        String sent = command + " | nomore";
        output.write((sent + "\n").getBytes(StandardCharsets.UTF_8)); output.flush();
        String result = receive(prompt, command, idleSeconds, totalSeconds);
        String body = result.substring(0, result.lastIndexOf(prompt)).trim();
        if (body.startsWith(sent)) body = body.substring(sent.length()).stripLeading();
        if (Pattern.compile("(?im)^\\s*(?:%|syntax error|error:|unknown command|invalid command|permission denied|access denied)").matcher(body).find())
            throw new CommandRejectedException();
        return body;
    }
    public static class CommandRejectedException extends IOException {
        CommandRejectedException() { super("DmOS rejected read-only command"); }
    }
    static class CommandTimeoutException extends IOException {
        CommandTimeoutException(String command, long seconds, String limit) {
            super("Tempo limite de " + seconds + " s (" + limit + ") aguardando a CLI SSH em " + command + ".");
        }
    }

    private String receive(String expected, String command, int idleSeconds, int totalSeconds) throws Exception {
        var bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long started = clock.getAsLong();
        long lastActivity = started;
        long totalNanos = TimeUnit.SECONDS.toNanos(totalSeconds);
        long idleNanos = TimeUnit.SECONDS.toNanos(idleSeconds);
        while (true) {
            long now = clock.getAsLong();
            if (now - started >= totalNanos) {
                throw new CommandTimeoutException(command, totalSeconds, "duração total");
            }
            if (now - lastActivity >= idleNanos) {
                throw new CommandTimeoutException(command, idleSeconds, "sem receber dados");
            }
            int available = input.available();
            if (available > 0) {
                do {
                    int n = input.read(buffer, 0, Math.min(buffer.length, available));
                    if (n < 0) throw new EOFException("SSH CLI closed");
                    if (bytes.size() + n > 4 * 1024 * 1024) throw new IOException("SSH output too large");
                    bytes.write(buffer, 0, n);
                    lastActivity = clock.getAsLong();
                    if (lastActivity - started >= totalNanos) {
                        throw new CommandTimeoutException(command, totalSeconds, "duração total");
                    }
                    available = input.available();
                } while (available > 0);

                String result = bytes.toString(StandardCharsets.UTF_8);
                String last = clean(result.substring(result.lastIndexOf('\n') + 1)).trim();
                if (expected == null ? last.matches("[\\p{L}\\p{N}_.:@/-]{1,128}[>#]") : last.equals(expected)) {
                    return clean(result);
                }
            }
            if (channel.isClosed()) throw new EOFException("SSH CLI closed before prompt");
            Thread.sleep(10);
        }
    }
    static String clean(String text) { return text.replaceAll("\\x1B\\[[0-?]*[ -/]*[@-~]", "").replace("\r", ""); }
    public void close() { channel.disconnect(); }
}
