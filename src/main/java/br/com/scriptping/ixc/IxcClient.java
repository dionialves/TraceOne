package br.com.scriptping.ixc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class IxcClient {
    private final String url, token;
    private final ObjectMapper mapper;
    private final HttpClient http;

    @org.springframework.beans.factory.annotation.Autowired
    public IxcClient(@Value("${IXC_URL:}") String url, @Value("${IXC_TOKEN:}") String token,
            ObjectMapper mapper) {
        this(url, token, mapper,
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
    }

    IxcClient(String url, String token, ObjectMapper mapper, HttpClient http) {
        this.http = http;
        this.url = url.replaceAll("/+$", ""); this.token = token;
        this.mapper = mapper;
    }

    // Do not include credentials in generated toString/log output.
    public static final class Login {
        public final String id, mac, ip, pppoe, pppoePassword, equipmentPassword, connectionPort, planId;
        Login(JsonNode row, String mac) {
            this.planId = field(row, "id_grupo");
            this.id = field(row, "id"); this.mac = mac; this.ip = field(row, "ip");
            this.pppoe = field(row, "login"); this.pppoePassword = field(row, "senha");
            this.equipmentPassword = field(row, "senha_router1"); this.connectionPort = field(row, "porta_http");
        }
        private static String field(JsonNode row, String key) { return row.path(key).asText(""); }
    }

    public static String normalizeMac(String value) {
        if (value == null || !value.matches("(?i)([0-9a-f]{12}|([0-9a-f]{2}:){5}[0-9a-f]{2}|([0-9a-f]{2}-){5}[0-9a-f]{2}|([0-9a-f]{4}\\.){2}[0-9a-f]{4})"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "MAC inválido.");
        String hex = value.replaceAll("[:.\\-]", "").toUpperCase(Locale.ROOT);
        return hex.replaceAll("(..)(?!$)", "$1:");
    }

    public List<Login> findByMac(String value) {
        return findByMacs(List.of(value));
    }

    public List<Login> findByMacs(Collection<String> values) {
        var macs = values.stream().map(IxcClient::normalizeMac).distinct().toList();
        if (macs.isEmpty()) return List.of();
        if (!configured()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "Configure IXC_URL e IXC_TOKEN no .env.");
        try {
            var result = new LinkedHashMap<String, Login>();
            var allowed = new HashSet<>(macs);
            boolean single = macs.size() == 1;
            int pageSize = 1000;
            int received = 0;
            for (int page = 1; ; page++) {
                // IXC documents IN for numbers only. Read a shared inventory for multiple MACs.
                var body = Map.of("qtype", single ? "radusuarios.mac" : "radusuarios.id",
                    "query", single ? macs.getFirst() : "0", "oper", single ? "=" : ">",
                    "page", Integer.toString(page), "rp", Integer.toString(pageSize),
                    "sortname", "radusuarios.id", "sortorder", "asc");
                var root = listPage("radusuarios", body);
                for (var login : parseRows(root, allowed)) result.put(login.mac + ":" + login.id, login);
                received += root.path("registros").size();
                if (received >= root.path("total").asInt()) break;
                if (page >= 100 || root.path("registros").isEmpty()) throw unavailable();
            }
            return List.copyOf(result.values());
        } catch (ResponseStatusException ex) { throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (Exception ex) { throw unavailable(); }
    }

    public boolean hasUniqueLogin(String login) {
        if (!configured()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "Configure IXC_URL e IXC_TOKEN no .env.");
        try {
            return uniqueLogin(login) != null;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (java.io.IOException | IllegalArgumentException ex) {
            throw unavailable();
        }
    }

    private JsonNode uniqueLogin(String login) throws java.io.IOException, InterruptedException {
        var page = listPage("radusuarios", Map.of("qtype", "radusuarios.login",
            "query", login, "oper", "=", "page", "1", "rp", "2",
            "sortname", "radusuarios.id", "sortorder", "asc"));
        var records = page.path("registros");
        return page.path("total").asInt() == 1 && records.size() == 1
            && login.equals(records.get(0).path("login").asText("").strip()) ? records.get(0) : null;
    }

    public void validateActiveContractLogin(String login, java.util.function.Consumer<String> progress) {
        if (!configured()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "A integração com o IXC precisa estar configurada.");
        try {
            progress.accept("Consultando o login no IXC.");
            var account = uniqueLogin(login);
            if (account == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                "O IXC não retornou um cadastro único para o login informado.");
            if (!"S".equalsIgnoreCase(account.path("ativo").asText())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "O login está inativo no IXC.");
            }

            progress.accept("Login ativo. Consultando o contrato associado.");
            String contractId = account.path("id_contrato").asText();
            if (!contractId.matches("[1-9][0-9]*")) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "O login não tem contrato associado no IXC.");
            }
            var page = listPage("cliente_contrato", Map.of("qtype", "cliente_contrato.id",
                "query", contractId, "oper", "=", "page", "1", "rp", "2",
                "sortname", "cliente_contrato.id", "sortorder", "asc"));
            var records = page.path("registros");
            if (page.path("total").asInt() != 1 || records.size() != 1
                || !contractId.equals(records.get(0).path("id").asText())
                || !"A".equalsIgnoreCase(records.get(0).path("status").asText())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "O contrato associado ao login não está ativo no IXC.");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (java.io.IOException | IllegalArgumentException ex) {
            throw unavailable();
        }
    }

    public boolean configured() {
        return !url.isBlank() && !token.isBlank();
    }

    public record RadioLogins(List<Login> logins, Set<String> activeLogins) {}

    /** Complete active-login directory, including accounts without a usable MAC. */
    public RadioLogins findActiveRadioLogins() {
        if (!configured()) throw unavailable();
        var logins = new ArrayList<Login>();
        var names = new HashSet<String>();
        try {
            int received = 0, expected = -1;
            for (int page = 1; ; page++) {
                var root = listPage("radusuarios", Map.of(
                    "qtype", "radusuarios.ativo", "query", "S", "oper", "=",
                    "page", Integer.toString(page), "rp", "1000",
                    "sortname", "radusuarios.id", "sortorder", "asc"));
                int total = root.path("total").asInt();
                if (page == 1) expected = total;
                if (total != expected) throw unavailable();
                var records = root.path("registros");
                for (var row : records) {
                    String active = row.path("ativo").asText().strip();
                    if ("N".equalsIgnoreCase(active)) continue;
                    if (!"S".equalsIgnoreCase(active)) throw unavailable();
                    String name = row.path("login").asText().strip();
                    if (name.isEmpty()) throw unavailable();
                    names.add(name);
                    try { logins.add(new Login(row, normalizeMac(row.path("mac").asText()))); }
                    catch (ResponseStatusException invalidMac) { /* Active name still matters. */ }
                }
                received += records.size();
                if (received > expected) throw unavailable();
                if (received == expected) break;
                if (page >= 100 || records.isEmpty()) throw unavailable();
            }
            return new RadioLogins(List.copyOf(logins), Set.copyOf(names));
        } catch (ResponseStatusException ex) { throw ex; }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw unavailable(); }
        catch (Exception ex) { throw unavailable(); }
    }

    public record FiberLogins(Map<String, String> byIdentifier, Set<String> activeLogins) {}

    public FiberLogins findFiberLogins(Set<String> identifiers) {
        var logins = new HashMap<String, String>();
        var activeLogins = new HashSet<String>();
        var ambiguous = new HashSet<String>();
        try {
            int received = 0;
            int expected = -1;
            for (int page = 1; ; page++) {
                var root = listPage("radusuarios", Map.of(
                    "qtype", "radusuarios.ativo", "query", "S", "oper", "=",
                    "page", Integer.toString(page), "rp", "1000",
                    "sortname", "radusuarios.id", "sortorder", "asc"));
                int total = root.path("total").asInt();
                if (page == 1) expected = total;
                if (total != expected) throw unavailable();
                var records = root.path("registros");
                for (var row : records) {
                    String status = row.path("ativo").asText().strip();
                    if ("N".equalsIgnoreCase(status)) continue;
                    if (!"S".equalsIgnoreCase(status)) throw unavailable();
                    String login = row.path("login").asText("").strip();
                    if (login.isEmpty()) throw unavailable();
                    activeLogins.add(login);
                    String identifier = normalizeFiberIdentifier(row.path("onu_mac").asText());
                    if (identifier == null || !identifiers.contains(identifier)) continue;
                    String previous = logins.putIfAbsent(identifier, login);
                    if (previous != null && !previous.equals(login)) ambiguous.add(identifier);
                }
                received += records.size();
                if (received > expected) throw unavailable();
                if (received == expected) break;
                if (page >= 100 || records.isEmpty()) throw unavailable();
            }
        } catch (ResponseStatusException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (Exception ex) {
            throw unavailable();
        }
        ambiguous.forEach(logins::remove);
        return new FiberLogins(Map.copyOf(logins), Set.copyOf(activeLogins));
    }

    public static String normalizeFiberIdentifier(String value) {
        if (value == null) return null;
        String identifier = value.strip();
        try {
            return normalizeMac(identifier);
        } catch (ResponseStatusException ex) {
            if (!identifier.matches("(?i)[a-z]{4}-?[0-9a-f]{8}")) return null;
            String serial = identifier.replace("-", "").toUpperCase(Locale.ROOT);
            return serial.matches("[0-9A-F]{12}") ? normalizeMac(serial) : serial;
        }
    }

    private JsonNode listPage(String resource, Map<String, String> body) throws java.io.IOException, InterruptedException {
        URI endpoint = URI.create((url.endsWith("/webservice/v1") ? url : url + "/webservice/v1") + "/" + resource);
        if (!"https".equalsIgnoreCase(endpoint.getScheme()) || endpoint.getHost() == null || endpoint.getUserInfo() != null)
            throw unavailable();
        var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(10))
            .header("Authorization", "Basic " + Base64.getEncoder().encodeToString(token.getBytes(StandardCharsets.UTF_8)))
            .header("ixcsoft", "listar").header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) throw unavailable();
        return readPage(response.body());
    }

    public record Plan(String download, String upload) {}
    public Plan findPlan(String id) {
        if (id == null || !id.matches("[1-9][0-9]*")) return new Plan("", "");
        try {
            URI endpoint = URI.create((url.endsWith("/webservice/v1") ? url : url + "/webservice/v1") + "/radgrupos");
            if (!"https".equalsIgnoreCase(endpoint.getScheme()) || endpoint.getHost() == null || endpoint.getUserInfo() != null)
                throw new IllegalArgumentException();
            var body = Map.of("qtype", "radgrupos.id", "query", id, "oper", "=", "page", "1", "rp", "1");
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Basic " + Base64.getEncoder().encodeToString(token.getBytes(StandardCharsets.UTF_8)))
                .header("ixcsoft", "listar").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) throw unavailable();
            var rows = readPage(response.body()).path("registros");
            if (rows.isEmpty()) return new Plan("", "");
            var row = rows.get(0);
            return new Plan(row.path("download").asText(""), row.path("upload").asText(""));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt(); throw unavailable();
        } catch (Exception ex) { throw unavailable(); }
    }

    private JsonNode readPage(String body) throws java.io.IOException {
        var root = mapper.readTree(body);
        if (root == null || "error".equalsIgnoreCase(root.path("type").asText())
                || root.path("total").asInt(-1) < 0 || root.path("total").asInt() > 100000) throw unavailable();
        if (root.path("total").asInt() == 0 && root.path("registros").isNull()) return root;
        if (root.path("total").asInt() == 0 && !root.has("registros")) return root;
        if (!root.path("registros").isArray()) throw unavailable();
        return root;
    }

    private List<Login> parseRows(JsonNode root, Set<String> allowed) {
        List<Login> logins = new ArrayList<>();
        for (var row : root.path("registros")) {
            String mac;
            try { mac = normalizeMac(row.path("mac").asText()); }
            catch (ResponseStatusException ex) { continue; }
            if (allowed.contains(mac)) logins.add(new Login(row, mac));
        }
        return List.copyOf(logins);
    }

    List<Login> parse(String body, String mac) throws java.io.IOException {
        return parseRows(readPage(body), Set.of(normalizeMac(mac)));
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY,
            "Não foi possível consultar o IXC. Verifique URL, token, permissões e disponibilidade da API.");
    }
}
