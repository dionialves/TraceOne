package br.com.scriptping.zabbix;


import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ZabbixClientTests {

    private static final String INVENTORY = """
    {"jsonrpc":"2.0","id":1,"result":[{"hostid":"1","host":"router","name":"Roteador principal","interfaces":[{"ip":"10.0.0.2","main":"0","type":"1"},{"ip":"10.0.0.1","main":"1","type":"1"}],"hostgroups":[{"groupid":"5","name":"Rede"},{"groupid":"6","name":"Matriz"}]}]}
    """;

    @Test
    void logsInReusesSessionRenewsAndLogsOut() throws Exception {
        try (var api = new FakeApi(false)) {
            var client = new ZabbixClient(api.url(), "monitor", "secret # $ value");
            var hosts = client.fetch();
            assertThat(hosts).hasSize(1);
            assertThat(hosts.getFirst().name()).isEqualTo("Roteador principal");
            assertThat(hosts.getFirst().ip()).isEqualTo("10.0.0.1");
            assertThat(hosts.getFirst().groups()).hasSize(2);
            client.fetch();
            assertThat(api.logins.get()).isEqualTo(1);
            api.expire = true;
            client.fetch();
            assertThat(api.logins.get()).isEqualTo(2);
            client.logout();
            assertThat(api.methods).containsExactly(
                "apiinfo.version",
                "user.login",
                "host.get",
                "trigger.get",
                "host.get",
                "trigger.get",
                "host.get",
                "user.login",
                "host.get",
                "trigger.get",
                "user.logout"
            );
            assertThat(api.violations).isEmpty();
        }
    }

    @Test
    void rejectsInvalidCredentialsWithoutFetchingInventory() throws Exception {
        try (var api = new FakeApi(true)) {
            var client = new ZabbixClient(api.url(), "monitor", "secret # $ value");
            assertThatThrownBy(client::fetch)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Falha no login")
                .hasMessageNotContaining("secret");
            assertThat(api.methods).containsExactly("apiinfo.version", "user.login");
        }
    }

    @Test
    void supportsZabbix60AuthenticationGroupsAndSessionRenewal() throws Exception {
        try (var api = new FakeApi(false, "6.0.32")) {
            var client = new ZabbixClient(api.url(), "monitor", "secret # $ value");
            var hosts = client.fetch();
            assertThat(hosts.getFirst().groups())
                .extracting(Host.Group::name)
                .containsExactly("Rede", "Matriz");
            api.expire = true;
            client.fetch();
            assertThat(api.logins.get()).isEqualTo(2);
            client.logout();
            assertThat(api.violations).isEmpty();
        }
    }

    @Test
    void importsAcknowledgedIcmpHostsAndClearsFlagOnNextSync() throws Exception {
        try (var api = new FakeApi(false)) {
            var client = new ZabbixClient(api.url(), "monitor", "secret # $ value");
            for (String name : List.of(
                "High ICMP ping loss",
                "High ICMP ping response time",
                "Unavailable by ICMP ping"
            )) {
                api.triggers =
                    "[{\"hosts\":[{\"hostid\":\"1\"}],\"lastEvent\":{\"acknowledged\":\"1\",\"name\":\"" +
                    name +
                    "\"}}]";
                assertThat(client.fetch().getFirst().acknowledgedIcmpProblem()).as(name).isTrue();
            }
            api.triggers =
                "[{\"hosts\":[{\"hostid\":\"1\"}],\"lastEvent\":{\"acknowledged\":\"0\",\"name\":\"Unavailable by ICMP ping\"}}]";
            assertThat(client.fetch().getFirst().acknowledgedIcmpProblem()).isFalse();
            for (String name : List.of("Disk space low", "High ICMP ping packet loss",
                "ICMP ping response time is too high", "Latência alta", "Perda de pacotes",
                "High latency", "Unavailable by ICMP ping on another service")) {
                api.triggers =
                    "[{\"hosts\":[{\"hostid\":\"1\"}],\"lastEvent\":{\"acknowledged\":\"1\",\"name\":\"" +
                    name + "\"}}]";
                assertThat(client.fetch().getFirst().acknowledgedIcmpProblem()).as(name).isFalse();
            }
            api.triggers = "[]";
            assertThat(client.fetch().getFirst().acknowledgedIcmpProblem()).isFalse();
        }
    }

    @Test
    void discoveryDoesNotFetchTriggersAndSyncSendsExplicitSelections() throws Exception {
        try (var api = new FakeApi(false)) {
            var client = new ZabbixClient(api.url(), "monitor", "secret # $ value");
            assertThat(client.discover(java.util.Set.of())).isEmpty();
            assertThat(api.methods).isEmpty();
            client.discover(java.util.Set.of("5"));
            assertThat(api.methods).doesNotContain("trigger.get");
            assertThat(api.lastHostParams.path("groupids").get(0).asText()).isEqualTo("5");
            assertThat(api.lastHostParams.has("hostids")).isFalse();
            client.fetchSelected(java.util.Set.of("5"), java.util.Set.of("1"));
            assertThat(api.lastHostParams.path("groupids").get(0).asText()).isEqualTo("5");
            assertThat(api.lastHostParams.path("hostids").get(0).asText()).isEqualTo("1");
            assertThat(api.methods).contains("trigger.get");
            int before = api.methods.size();
            assertThat(client.fetchSelected(java.util.Set.of("5"), java.util.Set.of())).isEmpty();
            assertThat(api.methods).hasSize(before);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"5.0.0", "garbage", "7", ""})
    void unsupportedOrMalformedVersionStopsBeforeLogin(String version) throws Exception {
        try (var api = new FakeApi(false, version)) {
            var client = new ZabbixClient(api.url(), "monitor", "secret # $ value");
            assertThatIllegalStateException().isThrownBy(client::fetch).withMessageContaining("Versão");
            assertThat(api.methods).containsExactly("apiinfo.version");
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"6.0.32", "6.2.0", "6.4.0", "7.0.0"})
    void authenticationAndGroupSelectorsFollowVersionBoundaries(String version) throws Exception {
        try (var api = new FakeApi(false, version)) {
            var client = new ZabbixClient(api.url(), "monitor", "secret # $ value");
            assertThat(client.fetch().getFirst().groups()).extracting(Host.Group::id).containsExactly("5", "6");
            assertThat(api.lastHostParams.has(version.startsWith("6.0") ? "selectGroups" : "selectHostGroups")).isTrue();
            assertThat(api.violations).isEmpty();
        }
    }

    @Test
    void repeatedSessionExpirationRetriesOnlyOnceAndAllowsLaterRecovery() throws Exception {
        try (var api = new FakeApi(false)) {
            api.alwaysExpire = true;
            var client = new ZabbixClient(api.url(), "monitor", "secret # $ value");
            assertThatIllegalStateException().isThrownBy(client::fetch);
            assertThat(api.logins.get()).isEqualTo(2);
            api.alwaysExpire = false;
            assertThat(client.fetch()).hasSize(1);
            assertThat(api.logins.get()).isEqualTo(3);
        }
    }

    @Test
    void absentInterfacesAndGroupsHaveExplicitFallbacks() throws Exception {
        try (var api = new FakeApi(false)) {
            api.inventory = "{\"result\":[{\"hostid\":\"h\",\"host\":\"fallback-name\"}]}";
            var client = new ZabbixClient(api.url(), "monitor", "secret # $ value");
            var host = client.fetch().getFirst();
            assertThat(host.name()).isEqualTo("fallback-name");
            assertThat(host.ip()).isEmpty();
            assertThat(host.groups()).containsExactly(new Host.Group("ungrouped", "Sem grupo"));
        }
    }

    @Test
    void groupsAreSortedAndConnectionTestChecksReadPermissions() throws Exception {
        try (var api = new FakeApi(false)) {
            var client = new ZabbixClient(api.url(), "monitor", "secret # $ value");
            client.testConnection();
            assertThat(api.methods).containsExactly("apiinfo.version", "user.login", "hostgroup.get");
            assertThat(client.groups()).extracting(Host.Group::name).containsExactly("alpha", "Zulu");
            assertThat(api.logins.get()).isEqualTo(1);
        }
    }

    @Test
    void mapsActiveNonIcmpProblemsUsingEventSeverityAndClearsRecoveredProblems() throws Exception {
        try (var api = new FakeApi(false)) {
            var client = new ZabbixClient(api.url(), "monitor", "secret # $ value");
            api.problems = """
                [{"eventid":"e1","objectid":"42","name":"Temperatura alta","severity":"4","clock":"100","r_eventid":"0"},
                 {"eventid":"e2","objectid":"42","name":"Recuperado","severity":"5","clock":"90","r_eventid":"99"}]
                """;
            api.triggers = """
                [{"triggerid":"42","hosts":[{"hostid":"1"}]}]
                """;
            var states = client.activeIncidents(List.of("1", "2"));
            assertThat(states.get("1")).containsExactly(new ZabbixClient.Incident("Temperatura alta", 4, "e1", 100000));
            assertThat(states).doesNotContainKey("2");
            api.problems = api.problems.replace("\"r_eventid\":\"0\"", "\"r_eventid\":\"0\",\"acknowledged\":\"1\"");
            assertThat(client.activeIncidents(List.of("1")).get("1").getFirst().acknowledged()).isTrue();
            api.problems = api.problems.replace("\"acknowledged\":\"1\"", "\"acknowledged\":\"1\",\"acknowledges\":[{\"message\":\"\"},{\"message\":\" \"},{\"message\":\"Primeira\"},{\"message\":\"Segunda\"}]");
            var withMessages = client.activeIncidents(List.of("1")).get("1").getFirst();
            assertThat(withMessages.messageCount()).isEqualTo(2);
            assertThat(withMessages.hasMessages()).isTrue();
            assertThat(withMessages.closing()).isFalse();
            api.problems = api.problems.replace("{\"message\":\"Segunda\"}", "{\"message\":\"Segunda\",\"action\":\"5\"}");
            assertThat(client.activeIncidents(List.of("1")).get("1").getFirst().closing()).isTrue();
            api.problems = "[]";
            assertThat(client.activeIncidents(List.of("1")).get("1")).isEmpty();
        }
    }

    @Test
    void mapHostsUsesEnabledStatusRegardlessOfInterfaceAvailability() throws Exception {
        try (var api = new FakeApi(false)) {
            var client = new ZabbixClient(api.url(), "monitor", "secret # $ value");
            api.inventory = """
                {"result":[{"hostid":"1","name":"Switch","status":"0","hostgroups":[{"groupid":"g","name":"POP"}],"interfaces":[{"available":"1"}]},
                 {"hostid":"2","name":"Disabled","status":"1","hostgroups":[],"interfaces":[]},
                 {"hostid":"3","name":"Unknown","status":"0","hostgroups":[],"interfaces":[{"available":"0"}]}]}
                """;
            var hosts = client.mapHosts(java.util.Set.of("g"), java.util.Set.of("1"));
            assertThat(hosts).extracting(ZabbixClient.MapHost::id).containsExactly("1", "2", "3");
            assertThat(hosts).extracting(ZabbixClient.MapHost::monitoring).containsExactly("monitored", "disabled", "monitored");
            assertThat(api.lastHostParams.has("filter")).isFalse();
            assertThat(api.methods.stream().filter("host.get"::equals).count()).isEqualTo(2);
            var incidents = client.activeIncidents(List.of("1", "2", "3"), true);
            assertThat(incidents).containsKeys("1", "2", "3");
            assertThat(api.lastHostParams.has("filter")).isFalse();
            assertThat(api.violations).isEmpty();
        }
    }

    @Test void selectsHistoryWithVersionAppropriateParameter() throws Exception {
        for (String version : List.of("6.0.0", "6.2.0", "6.4.0", "7.0.0")) {
            try (var api = new FakeApi(false, version)) {
                var client = new ZabbixClient(api.url(), "monitor", "secret # $ value");
                assertThat(client.incidentDetails("99", List.of("1"))).isNull();
                assertThat(api.lastEventParams.has(version.startsWith("6.") ? "select_acknowledges" : "selectAcknowledges")).isTrue();
                assertThat(api.lastEventParams.path("value").asInt()).isEqualTo(1);
                assertThat(api.violations).isEmpty();
            }
        }
    }

    @Test void readsHistoryAndAcceptsObjectMutationResult() throws Exception {
        try (var api = new FakeApi(false)) {
            api.events = """
                [{"eventid":"99","objectid":"8","name":"Link","severity":"4","acknowledged":"1","r_eventid":"0",
                  "acknowledges":[{"clock":"10","action":"6","userid":"2","message":"Investigando"}]}]
                """;
            api.triggers = "[{\"triggerid\":\"8\",\"manual_close\":\"1\"}]";
            var client = new ZabbixClient(api.url(), "monitor", "secret # $ value");
            var details = client.incidentDetails("99", List.of("1"));
            assertThat(details.manualClose()).isTrue();
            assertThat(details.writable()).isTrue();
            assertThat(details.history().getFirst().message()).isEqualTo("Investigando");
            assertThat(details.history().getFirst().timestamp()).isEqualTo(10000);
            client.updateIncident("99", 14, "Mensagem", 3);
            assertThat(api.lastUpdate.path("action").asInt()).isEqualTo(14);
            assertThat(api.lastUpdate.path("severity").asInt()).isEqualTo(3);
            assertThat(api.lastUpdate.path("eventids").get(0).asText()).isEqualTo("99");
            api.rejectUpdate = true;
            assertThatThrownBy(() -> client.updateIncident("99", 4, "Mensagem", null)).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test void occurrenceHistoryScopesTriggerAndHostAndJoinsRecoveryTimestamps() throws Exception {
        try (var api = new FakeApi(false)) {
            api.events = """
                [{"eventid":"99","objectid":"8","name":"Link","clock":"100","r_eventid":"0",
                  "hosts":[{"hostid":"1","name":"Router"}],"opdata":"23 ms"}]
                """;
            api.occurrences = """
                [{"eventid":"99","clock":"100","r_eventid":"0","acknowledged":"0","acknowledges":[{"message":"Atual"},{"message":" "}]},
                 {"eventid":"98","clock":"50","r_eventid":"1000","acknowledged":"1","acknowledges":[{"message":"Anterior"},{"message":"Resolvido"}]},
                 {"eventid":"97","clock":"20","r_eventid":"1001","acknowledged":"0"}]
                """;
            api.recoveries = "[{\"eventid\":\"1000\",\"clock\":\"80\"}]";
            var client = new ZabbixClient(api.url(), "monitor", "secret # $ value");
            var rows = client.incidentOccurrences("99", List.of("1", "2"));
            assertThat(api.occurrenceParams.path("objectids").get(0).asText()).isEqualTo("8");
            assertThat(api.occurrenceParams.path("hostids").size()).isEqualTo(1);
            assertThat(api.occurrenceParams.path("hostids").get(0).asText()).isEqualTo("1");
            assertThat(api.occurrenceParams.path("limit").asInt()).isEqualTo(20);
            assertThat(api.occurrenceParams.path("value").asInt()).isEqualTo(1);
            assertThat(rows).hasSize(3);
            assertThat(rows.get(0).messageCount()).isEqualTo(1);
            assertThat(rows.get(1).messageCount()).isEqualTo(2);
            assertThat(rows.get(2).messageCount()).isZero();
            assertThat(api.occurrenceParams.path("selectAcknowledges").get(0).asText()).isEqualTo("message");
            assertThat(rows.get(0).resolved()).isFalse();
            assertThat(rows.get(0).recoveredAt()).isNull();
            assertThat(rows.get(1).acknowledged()).isTrue();
            assertThat(rows.get(1).recoveredAt()).isEqualTo(80000L);
            assertThat(rows.get(2).resolved()).isTrue();
            assertThat(rows.get(2).recoveredAt()).isNull();
            assertThat(api.violations).isEmpty();
        }
    }

    @Test void summaryKeepsEventDataSeparateFromLatestItemValueAndCollectionClock() throws Exception {
        for (String version : List.of("6.0.0", "6.4.0", "7.0.0")) {
            try (var api = new FakeApi(false, version)) {
                api.events = """
                    [{"eventid":"99","objectid":"8","clock":"100","opdata":"Evento: -79 dBm"}]
                    """;
                api.items = """
                    [{"itemid":"44","hostid":"1","name":"Signal","lastvalue":"-68","units":"dBm","lastclock":"200"}]
                    """;
                var client = new ZabbixClient(api.url(), "monitor", "secret # $ value");
                var details = client.incidentDetails("99", List.of("1"));
                assertThat(details.operationalData()).isEqualTo("Evento: -79 dBm");
                assertThat(details.latestReading().value()).isEqualTo("-68");
                assertThat(details.latestReading().units()).isEqualTo("dBm");
                assertThat(details.latestReading().collectedAt()).isEqualTo(200000L);
                assertThat(details.timestamp()).isEqualTo(100000L);
                assertThat(api.lastItemParams.path("triggerids").get(0).asText()).isEqualTo("8");
                assertThat(api.lastItemParams.has("hostids")).isFalse();
                assertThat(api.methods).doesNotContain("problem.get");
                assertThat(api.violations).isEmpty();
            }
        }
    }

    @Test void summaryDoesNotGuessItemOrCollectionTimeAndToleratesOptionalReadFailure() throws Exception {
        try (var api = new FakeApi(false)) {
            api.events = "[{\"eventid\":\"99\",\"objectid\":\"8\",\"clock\":\"100\"}]";
            api.problems = "[{\"eventid\":\"99\",\"opdata\":\"Evento: 0.023 s\"}]";
            var client = new ZabbixClient(api.url(), "monitor", "secret # $ value");
            for (String items : List.of("[]",
                "[{\"itemid\":\"1\"},{\"itemid\":\"2\"}]",
                "[{\"itemid\":\"1\",\"hostid\":\"1\",\"lastvalue\":\"0\",\"lastclock\":\"0\"}]",
                "[{\"itemid\":\"1\",\"hostid\":\"2\",\"lastvalue\":\"42\",\"lastclock\":\"200\"}]")) {
                api.items = items;
                var details = client.incidentDetails("99", List.of("1"));
                assertThat(details.latestReading()).isNull();
                assertThat(details.operationalData()).isEqualTo("Evento: 0.023 s");
            }
            api.rejectItems = true;
            assertThat(client.incidentDetails("99", List.of("1")).latestReading()).isNull();
            api.problems = "[]";
            api.events = "[{\"eventid\":\"99\",\"objectid\":\"8\",\"opdata\":\"{ITEM.LASTVALUE1}\"}]";
            assertThat(client.incidentDetails("99", List.of("1")).operationalData()).isEmpty();
        }
    }

    @Test void hostHistoryQueriesOnlyProblemEventsWithoutATimeLimitAndKeepsRecoveryState() throws Exception {
        try (var api = new FakeApi(false)) {
            api.occurrences = """
                [{"eventid":"101","name":"Recovered","clock":"200","severity":"2","r_eventid":"102"},
                 {"eventid":"99","name":"Active","clock":"100","severity":"4","r_eventid":"0"}]
                """;
            var client = new ZabbixClient(api.url(), "monitor", "secret");
            var history = client.hostIncidentHistory("1", 5);
            assertThat(history).extracting(ZabbixClient.HostIncident::resolved).containsExactly(true, false);
            assertThat(history).extracting(ZabbixClient.HostIncident::timestamp).containsExactly(200000L, 100000L);
            assertThat(api.occurrenceParams.path("hostids").get(0).asText()).isEqualTo("1");
            assertThat(api.occurrenceParams.path("value").asInt()).isEqualTo(1);
            assertThat(api.occurrenceParams.path("limit").asInt()).isEqualTo(5);
            assertThat(api.occurrenceParams.has("time_from")).isFalse();
            client.hostIncidentHistory("1", null);
            assertThat(api.occurrenceParams.has("limit")).isFalse();
        }
    }

    private static class FakeApi implements AutoCloseable {

        final HttpServer server;
        final AtomicInteger logins = new AtomicInteger();
        final List<String> methods = new ArrayList<>();
        final List<String> violations = new ArrayList<>();
        volatile boolean expire;
        volatile boolean alwaysExpire;
        String inventory = INVENTORY;
        com.fasterxml.jackson.databind.JsonNode lastHostParams;
        String problems = "[]", items = "[]";
        boolean rejectItems;
        com.fasterxml.jackson.databind.JsonNode lastItemParams;
        String events = "[]", occurrences = "[]", recoveries = "[]";
        com.fasterxml.jackson.databind.JsonNode occurrenceParams;
        com.fasterxml.jackson.databind.JsonNode lastEventParams;
        boolean rejectUpdate;
        com.fasterxml.jackson.databind.JsonNode lastUpdate;
        String triggers = "[]";
        final String version;

        FakeApi(boolean rejectLogin) throws Exception {
            this(rejectLogin, "7.0.0");
        }

        FakeApi(boolean rejectLogin, String version) throws Exception {
            this.version = version;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api_jsonrpc.php", exchange -> {
                if (
                    exchange.getRequestHeaders().getFirst("Content-Length") == null ||
                    exchange.getRequestHeaders().getFirst("Transfer-Encoding") != null
                ) violations.add("JSON body must have explicit length");
                var request = new ObjectMapper().readTree(exchange.getRequestBody());
                String method = request.path("method").asText();
                methods.add(method);
                if (method.equals("host.get")) lastHostParams = request.path("params");
                String authorization = exchange.getRequestHeaders().getFirst("Authorization");
                String response;
                if (method.equals("apiinfo.version")) {
                    if (authorization != null || request.has("auth")) violations.add(
                        "Version must not contain authorization"
                    );
                    response = "{\"result\":\"" + version + "\"}";
                } else if (method.equals("user.login")) {
                    if (authorization != null) violations.add(
                        "Login must not contain authorization"
                    );
                    if (
                        !request.path("params").path("username").asText().equals("monitor") ||
                        !request.path("params").path("password").asText().equals("secret # $ value")
                    ) violations.add("Credentials mismatch");
                    int number = logins.incrementAndGet();
                    response = rejectLogin
                        ? "{\"error\":{\"data\":\"Login failed\"}}"
                        : "{\"result\":\"session-" + number + "\"}";
                } else {
                    boolean legacy = version.startsWith("6.0.") || version.startsWith("6.2.");
                    if (legacy) {
                        if (
                            authorization != null ||
                            !request
                                .path("auth")
                                .asText()
                                .equals("session-" + logins.get())
                        ) violations.add("Invalid legacy session");
                        if (
                            method.equals("host.get") && version.startsWith("6.0.") &&
                            (!request.path("params").has("selectGroups") ||
                                request.path("params").has("selectHostGroups"))
                        ) violations.add("Invalid legacy groups selector");
                    } else if (
                        !("Bearer session-" + logins.get()).equals(authorization) ||
                        request.has("auth")
                    ) violations.add("Invalid session");
                    if (method.equals("user.logout")) response = "{\"result\":true}";
                    else if (expire || alwaysExpire) {
                        expire = false;
                        response =
                            "{\"error\":{\"code\":-32602,\"data\":\"Session terminated, re-login, please.\"}}";
                    } else if (method.equals("trigger.get")) response =
                        "{\"result\":" + triggers + "}";
                    else if (method.equals("event.get")) {
                        lastEventParams = request.path("params");
                        if (lastEventParams.has("objectids") || (lastEventParams.has("hostids") && !lastEventParams.has("eventids"))) {
                            occurrenceParams = lastEventParams;
                            response = "{\"result\":" + occurrences + "}";
                        } else if (lastEventParams.path("eventids").get(0).asText().equals("99")) {
                            response = "{\"result\":" + events + "}";
                        } else response = "{\"result\":" + recoveries + "}";
                    }
                    else if (method.equals("event.acknowledge")) {
                        lastUpdate = request.path("params");
                        response = rejectUpdate ? "{\"error\":{\"data\":\"No permissions\"}}" : "{\"result\":{\"eventids\":[\"99\"]}}";
                    }
                    else if (method.equals("item.get")) {
                        lastItemParams = request.path("params");
                        response = rejectItems ? "{\"error\":{\"data\":\"Denied\"}}" : "{\"result\":" + items + "}";
                    }
                    else if (method.equals("problem.get")) response = "{\"result\":" + problems + "}";
                    else if (method.equals("hostgroup.get")) response = "{\"result\":[{\"groupid\":\"2\",\"name\":\"Zulu\"},{\"groupid\":\"1\",\"name\":\"alpha\"}]}";
                    else response = version.startsWith("6.0.") ? inventory.replace("hostgroups", "groups") : inventory;
                }
                byte[] body = response.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (var output = exchange.getResponseBody()) {
                    output.write(body);
                }
            });
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/api_jsonrpc.php";
        }

        public void close() {
            server.stop(0);
        }
    }
}
