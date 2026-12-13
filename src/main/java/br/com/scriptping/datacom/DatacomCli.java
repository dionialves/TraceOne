package br.com.scriptping.datacom;

import com.jcraft.jsch.ChannelShell;
import com.jcraft.jsch.Session;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** DmOS shell for inventory reads and targeted GPON provisioning changes. */
public class DatacomCli implements AutoCloseable {
    private static final int COMMAND_TIMEOUT_SECONDS = 10;
    private static final int CONFIG_IDLE_TIMEOUT_SECONDS = 30;
    private static final int CONFIG_SOCKET_TIMEOUT_SECONDS = 120;
    private static final Set<String> COMMANDS = Set.of("show platform", "show firmware", "show system cpu",
        "show system memory", "show system uptime", "show interface link",
        "show interface gpon brief", "show interface transceivers gpon status", "show running-config service-port", "show ip interface vrf all brief", "show ip interface brief", "show ipv6 interface brief");
    static final String PORT = "(?:gigabit-ethernet|ten-gigabit-ethernet|twenty-five-gigabit-ethernet|twenty-five-g-ethernet|forty-gigabit-ethernet|fifty-gigabit-ethernet|hundred-gigabit-ethernet|two-hundred-gigabit-ethernet|four-hundred-gigabit-ethernet|gpon|xgs-pon) [0-9]{1,3}/[0-9]{1,3}/[0-9]{1,3}";
    private static final Pattern PORT_COMMAND = Pattern.compile("show interface " + PORT + "(?: statistics)?");
    private static final String GPON_POSITION = "[0-9]{1,3}(?:/[0-9]{1,3}){2}";
    private static final Pattern ONU_CONFIG = Pattern.compile(
        "show running-config interface gpon " + GPON_POSITION + " onu [0-9]{1,4}");
    private static final Pattern ONU_SERVICES = Pattern.compile(
        "show running-config service-port gpon " + GPON_POSITION + " \\| context-match onu\\.[0-9]{1,4}\\[\\^0-9\\]");
    private static final Pattern ONU_COMMAND = Pattern.compile(
        "(?:show running-config interface gpon " + GPON_POSITION + "(?: onu [0-9]{1,4})?"
            + "|show interface gpon " + GPON_POSITION + " onu [0-9]{1,4}(?: optical-info)?)");
    private final Session session;
    private final ChannelShell channel;
    private final InputStream input;
    private final OutputStream output;
    private final String prompt;
    private java.util.function.Consumer<String> provisioningProgress;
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
    static boolean allowed(String command) { return COMMANDS.contains(command) || PORT_COMMAND.matcher(command).matches() || ONU_COMMAND.matcher(command).matches() || ONU_SERVICES.matcher(command).matches(); }
    public String command(String command) throws Exception {
        if (!allowed(command)) throw new IllegalArgumentException("Unsupported DmOS command");
        if (!command.startsWith("show running-config ")) {
            return readCommand(command, COMMAND_TIMEOUT_SECONDS, 0);
        }
        int previousTimeout = session.getTimeout();
        session.setTimeout((int) TimeUnit.SECONDS.toMillis(CONFIG_SOCKET_TIMEOUT_SECONDS));
        try {
            return readCommand(command, CONFIG_IDLE_TIMEOUT_SECONDS, 0);
        } finally {
            session.setTimeout(previousTimeout);
        }
    }
    void logProvisioning(java.util.function.Consumer<String> progress) {
        provisioningProgress = progress;
    }

    void beginOnuChange() throws Exception {
        write("config exclusive", configPrompt());
    }

    void enterGpon(String pon) throws Exception {
        write("interface gpon " + pon, gponPrompt(pon));
    }

    void topConfiguration() throws Exception {
        write("top", configPrompt());
    }

    void exitOnu(String pon) throws Exception {
        write("exit", gponPrompt(pon));
    }

    void stageOnuDescription(String number, String description) throws Exception {
        String onu = onuPrompt(number);
        write("onu " + number, onu);
        write("name \"" + description + "\"", onu);
    }

    void commitOnuChanges(String number) throws Exception {
        commit(onuPrompt(number));
    }

    private String onuPrompt(String number) {
        return prompt.substring(0, prompt.length() - 1) + "(config-gpon-onu-" + number + ")#";
    }

    private String gponPrompt(String pon) {
        return prompt.substring(0, prompt.length() - 1) + "(config-gpon-" + pon + ")#";
    }

    java.util.Optional<String> readOnu(String pon, String number) throws Exception {
        return readOnu(pon, number, null);
    }

    java.util.Optional<String> readOnu(String pon, String number, String configurationOnu) throws Exception {
        if (!pon.matches(GPON_POSITION) || !number.matches("[0-9]{1,4}")) {
            throw new IllegalArgumentException("Posição GPON inválida.");
        }
        String command = "show interface gpon " + pon + " onu " + number;
        String body = exchangeRead((configurationOnu == null ? "" : "do ") + command + " | nomore",
            configurationOnu == null ? prompt : onuPrompt(configurationOnu), COMMAND_TIMEOUT_SECONDS, 0);
        return onuExistsInReply(number, body) ? java.util.Optional.of(body) : java.util.Optional.empty();
    }

    static boolean onuExistsInReply(String number, String body) throws IOException {
        String safeBody = redactOutput(body);
        if (safeBody.matches("(?i)(?:%\\h*)?(?:Error:\\h*)?(?:The\\h+)?(?:requested\\h+)?ONU"
            + "(?:\\h+" + Pattern.quote(number) + ")?\\h+(?:does not exist|not found|was not found|is not configured)\\.?")
            || safeBody.matches("(?i)(?:%\\h*)?No entries found\\.?")
            || safeBody.matches("(?i)(?:[-\\h]*\\^\\h*\\R)?\\h*(?:%\\h*)?syntax error:\\h*incomplete path\\.?")) {
            return false;
        }
        var id = Pattern.compile("(?im)^\\h*(?:ONU[-\\h]+)?ID\\h*:\\h*([0-9]{1,4})\\h*$").matcher(safeBody);
        if (id.find()) {
            if (Integer.parseInt(id.group(1)) == Integer.parseInt(number)) return true;
        } else if (Pattern.compile("(?im)^\\h*serial[-\\h]+number\\h*:\\h*[a-z0-9-]{1,64}\\h*$")
            .matcher(safeBody).find()) {
            return true;
        }
        throw new IOException("A OLT não confirmou a presença da ONU solicitada.");
    }

    String readDuringOnuChange(String command) throws Exception {
        if (!allowed(command)) throw new IllegalArgumentException("Unsupported DmOS command");
        return readCommand("do " + command, configPrompt(), CONFIG_IDLE_TIMEOUT_SECONDS, 60);
    }

    private String configPrompt() {
        return prompt.substring(0, prompt.length() - 1) + "(config)#";
    }

    void changeOnu(String pon, String number, String description, java.util.List<String> services) throws Exception {
        if (!pon.matches("[0-9]{1,3}(?:/[0-9]{1,3}){2}") || !number.matches("[0-9]{1,4}")
            || services.stream().anyMatch(id -> !id.matches("[0-9]+"))
            || (description != null && !description.matches("[a-zA-Z0-9@._+-]{1,255}"))) {
            throw new IOException("Parâmetros inválidos para a configuração GPON.");
        }
        String base = prompt.substring(0, prompt.length() - 1);
        String config = configPrompt();
        String gpon = base + "(config-gpon-" + pon + ")#";
        for (String service : services) write("no service-port " + service, config);
        write("interface gpon " + pon, gpon);
        if (description == null) {
            write("no onu " + number, gpon);
            commit(gpon);
            return;
        }

        stageOnuDescription(number, description);
        commitOnuChanges(number);
    }

    void authorizeOnu(String pon, int number, String name, String serial, int vlan, Integer servicePort) throws Exception {
        if (!pon.matches(GPON_POSITION) || number < 0 || number > 9999 || vlan < 1 || vlan > 4094
            || (servicePort != null && servicePort < 1) || !name.matches("[a-zA-Z0-9@._+-]{1,64}") || !serial.matches("[A-Z0-9]{12}")) {
            throw new IOException("Parâmetros inválidos para autorização GPON.");
        }

        String base = prompt.substring(0, prompt.length() - 1);
        Pattern configPrompt = Pattern.compile(Pattern.quote(base) + "\\(config(?:-[a-zA-Z0-9/_.:-]+)?\\)#");
        java.util.function.Predicate<String> inConfiguration = configPrompt.asMatchPredicate();
        writeMatching("interface gpon " + pon, inConfiguration);
        writeMatching("onu " + number, inConfiguration);
        writeMatching("name \"" + name + "\"", inConfiguration);
        writeMatching("serial-number " + serial, inConfiguration);
        writeMatching("ethernet 1", inConfiguration);
        writeMatching("native vlan vlan-id " + vlan, inConfiguration);
        writeMatching("line-profile PPPoE-Simples", inConfiguration);
        writeMatching("snmp profile ONUs_Monitoring", inConfiguration);
        String service = "gpon " + pon + " onu " + number
            + " gem 1 match vlan vlan-id " + vlan + " action vlan replace vlan-id " + vlan
            + " description pppoe-" + name;
        if (servicePort == null) {
            writeMatching("service-port new", inConfiguration);
            writeMatching(service, inConfiguration);
        } else {
            writeMatching("service-port " + servicePort + " " + service, inConfiguration);
        }
        confirmCommit(writeMatching("commit", inConfiguration));
    }

    private void commit(String expected) throws Exception {
        confirmCommit(write("commit", expected));
    }

    private static void confirmCommit(String result) throws IOException {
        if (!Pattern.compile("(?im)^\\h*Commit complete\\.?\\h*$").matcher(result).find()) {
            throw new IOException("O DmOS não confirmou o commit." + (result.isBlank() ? "" : "\n" + redactOutput(result)));
        }
    }

    private String write(String command, String expected) throws Exception {
        return writeMatching(command, expected::equals);
    }

    private String writeMatching(String command, java.util.function.Predicate<String> expected) throws Exception {
        logCommand(command);
        output.write((command + "\n").getBytes(StandardCharsets.UTF_8));
        output.flush();
        String response = receiveMatching(expected, command, 20, 25).stripTrailing();
        String lastPrompt = response.substring(response.lastIndexOf('\n') + 1).strip();
        String reply = commandOutput(response, lastPrompt, command);
        var rejection = Pattern.compile("(?im)^\\h*(?:%|syntax error|error[: ]|failed|unknown command|invalid|permission denied|access denied|aborted).*")
            .matcher(reply);
        if (rejection.find()) {
            throw new IOException(redactOutput(reply));
        }
        return reply;
    }

    private void logCommand(String command) {
        if (provisioningProgress != null) provisioningProgress.accept("# " + command);
    }

    private static String redactOutput(String reply) {
        return reply.replaceAll("(?im)^.*\\b(?:password|secret|community|authentication-key)\\b.*$", "[linha protegida]");
    }

    private static String commandOutput(String result, String expected, String sent) {
        String body = result.substring(0, result.lastIndexOf(expected)).strip();
        if (body.equals(sent)) return "";
        return body.startsWith(sent + "\n") ? body.substring(sent.length() + 1) : body;
    }

    public String backupConfiguration(int timeoutSeconds) throws Exception {
        return readCommand("show running-config", timeoutSeconds, timeoutSeconds);
    }
    private String readCommand(String command, int idleSeconds, int totalSeconds) throws Exception {
        return readCommand(command, prompt, idleSeconds, totalSeconds);
    }

    private String readCommand(String command, String expected, int idleSeconds, int totalSeconds) throws Exception {
        String sent = command + " | nomore";
        String body = exchangeRead(sent, expected, idleSeconds, totalSeconds);
        String query = command.startsWith("do ") ? command.substring(3) : command;
        if ((ONU_CONFIG.matcher(query).matches() || ONU_SERVICES.matcher(query).matches()
            || query.equals("show running-config service-port"))
            && body.matches("(?i)%?\\h*No entries found\\.?")) {
            return "";
        }
        var rejection = Pattern.compile("(?im)^\\s*(?:%|syntax error|error:|unknown command|invalid command|permission denied|access denied).*")
            .matcher(body);
        if (rejection.find()) {
            if (command.startsWith("do ") || ONU_CONFIG.matcher(query).matches() || ONU_SERVICES.matcher(query).matches()) {
                throw new IOException(redactOutput(body));
            }
            throw new CommandRejectedException();
        }
        return body;
    }
    private String exchangeRead(String sent, String expected, int idleSeconds, int totalSeconds) throws Exception {
        logCommand(sent);
        output.write((sent + "\n").getBytes(StandardCharsets.UTF_8)); output.flush();
        String result = receive(expected, sent, idleSeconds, totalSeconds);
        return commandOutput(result, expected, sent);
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
        return receiveMatching(expected == null ? line -> line.matches("[\\p{L}\\p{N}_.:@/-]{1,128}[>#]") : expected::equals,
            command, idleSeconds, totalSeconds);
    }

    private String receiveMatching(java.util.function.Predicate<String> expected, String command, int idleSeconds,
                                   int totalSeconds) throws Exception {
        var bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long started = clock.getAsLong();
        long lastActivity = started;
        long totalNanos = TimeUnit.SECONDS.toNanos(totalSeconds);
        long idleNanos = TimeUnit.SECONDS.toNanos(idleSeconds);
        while (true) {
            long now = clock.getAsLong();
            if (totalNanos > 0 && now - started >= totalNanos) {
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
                    if (totalNanos > 0 && lastActivity - started >= totalNanos) {
                        throw new CommandTimeoutException(command, totalSeconds, "duração total");
                    }
                    available = input.available();
                } while (available > 0);

                String result = bytes.toString(StandardCharsets.UTF_8);
                String last = clean(result.substring(result.lastIndexOf('\n') + 1)).trim();
                if (expected.test(last)) {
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
