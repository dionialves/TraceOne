package br.com.scriptping.mikrotik;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import javax.net.ssl.*;

/** RouterOS API transport with bounded commands; may be reused serially across collections. */
final class RouterOsConnection implements AutoCloseable {
    private final Socket socket;
    private final InputStream input;
    private final OutputStream output;

    RouterOsConnection(String host, int port, boolean tls, String username, String password) throws IOException {
        socket = tls ? SSLSocketFactory.getDefault().createSocket() : new Socket();
        try {
            socket.connect(new InetSocketAddress(host, port), 3000);
            socket.setSoTimeout(4000);
            socket.setKeepAlive(true);
            if (socket instanceof SSLSocket ssl) {
                var parameters = ssl.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                ssl.setSSLParameters(parameters);
                ssl.startHandshake();
            }
            input = socket.getInputStream();
            output = socket.getOutputStream();
            try {
                command("/login", "=name=" + username, "=password=" + password);
            } catch (CommandRejectedException ex) {
                throw new AuthenticationRejectedException();
            }
        } catch (IOException | RuntimeException ex) {
            try { socket.close(); } catch (IOException closeError) { ex.addSuppressed(closeError); }
            throw ex;
        }
    }

    List<Map<String, String>> command(String... words) throws IOException {
        long deadline = System.nanoTime() + 15_000_000_000L;
        for (String word : words) {
            byte[] bytes = word.getBytes(StandardCharsets.UTF_8);
            writeLength(output, bytes.length);
            output.write(bytes);
        }
        output.write(0);
        output.flush();
        var rows = new ArrayList<Map<String, String>>();
        String rejection = null;
        int totalBytes = 0;
        for (int sentences = 0; sentences < 20000; sentences++) {
            var sentence = new ArrayList<String>();
            while (true) {
                if (System.nanoTime() > deadline) throw new IOException("API deadline exceeded");
                int size = readLength(input);
                if (size == 0) break;
                totalBytes += size;
                if (size > 1_048_576 || totalBytes > 8_388_608) throw new IOException("API response too large");
                byte[] bytes = input.readNBytes(size);
                if (bytes.length != size) throw new EOFException();
                sentence.add(new String(bytes, StandardCharsets.UTF_8));
            }
            if (sentence.isEmpty()) continue;
            var row = new LinkedHashMap<String, String>();
            for (String word : sentence) {
                if (!word.startsWith("=")) continue;
                int split = word.indexOf('=', 1);
                if (split > 1) row.put(word.substring(1, split), word.substring(split + 1));
            }
            switch (sentence.getFirst()) {
                case "!re" -> rows.add(row);
                case "!trap" -> rejection = row.getOrDefault("message", "");
                case "!fatal" -> throw new IOException("API connection closed");
                case "!done" -> {
                    if (rejection != null) throw new CommandRejectedException(rejection);
                    return rows;
                }
                default -> { }
            }
        }
        throw new IOException("Too many API sentences");
    }

    static final class AuthenticationRejectedException extends IOException {}

    static class CommandRejectedException extends IOException {
        private final String reason;
        CommandRejectedException() { this(""); }
        CommandRejectedException(String reason) { this.reason = reason; }
        boolean missingCommand() {
            String text = reason.toLowerCase(Locale.ROOT);
            return text.startsWith("no such command") || text.startsWith("bad command name");
        }
    }

    static void writeLength(OutputStream out, int length) throws IOException {
        if (length < 0x80) out.write(length);
        else if (length < 0x4000) { out.write((length >> 8) | 0x80); out.write(length); }
        else if (length < 0x200000) { out.write((length >> 16) | 0xc0); out.write(length >> 8); out.write(length); }
        else if (length < 0x10000000) {
            out.write((length >> 24) | 0xe0); out.write(length >> 16); out.write(length >> 8); out.write(length);
        } else { out.write(0xf0); out.write(length >> 24); out.write(length >> 16); out.write(length >> 8); out.write(length); }
    }

    static int readLength(InputStream in) throws IOException {
        int first = readByte(in);
        if (first < 0x80) return first;
        int count;
        long length;
        if (first < 0xc0) { count = 1; length = first & 0x3f; }
        else if (first < 0xe0) { count = 2; length = first & 0x1f; }
        else if (first < 0xf0) { count = 3; length = first & 0x0f; }
        else if (first == 0xf0) { count = 4; length = 0; }
        else throw new IOException("Unsupported API length");
        for (int i = 0; i < count; i++) length = (length << 8) | readByte(in);
        if (length > Integer.MAX_VALUE) throw new IOException("API word too large");
        return (int) length;
    }

    private static int readByte(InputStream in) throws IOException {
        int value = in.read();
        if (value < 0) throw new EOFException();
        return value;
    }

    @Override public void close() throws IOException { socket.close(); }
}
